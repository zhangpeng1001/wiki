package com.tudou.agent.wiki.service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.tudou.agent.wiki.dto.CheckItemDto;
import com.tudou.agent.wiki.dto.QualitySchemeResponse;
import com.tudou.agent.wiki.dto.SourceRef;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.util.StopWatch;

/**
 * 质检方案生成服务。
 *
 * <p>根据自然语言需求生成结构化质检方案：LLM 导航式获取 Wiki 规范上下文 → 组装 prompt →
 * LLM 结构化输出 → 白名单校验与参数补齐。</p>
 *
 * <p>改造后不再依赖向量检索，上下文获取改为调用 {@link WikiQueryService}（LLM 导航式：
 * 选页 → 读页）。来源追踪使用 LLM 选中的 Wiki 页，不再使用 {@code SourceTracker}。</p>
 *
 * <p>关键校验逻辑（保证下游可执行）：</p>
 * <ol>
 *   <li>checkCode 必须在 {@link CheckItemCatalog} 白名单中，非法项过滤并记录。</li>
 *   <li>用清单中的标准 checkName 覆盖模型输出，避免 LLM 写错名称。</li>
 *   <li>把通用图层名统一放到顶层 dataName，避免旧 prompt 里的 data_name 混入 params。</li>
 *   <li>只保留检查项声明的规则参数，并补齐缺失参数（缺失补 null），保证下游拿到稳定键集合。</li>
 * </ol>
 *
 * <p><b>LLM 失败处理（用户要求）：</b>方案生成 LLM 调用失败直接抛 {@link IllegalStateException}，
 * 不降级，不返回兜底方案。</p>
 */
@Service
public class SchemeGeneratorService {

    private static final Logger log = LoggerFactory.getLogger(SchemeGeneratorService.class);

    private final LlmCallService llmCallService;
    private final WikiQueryService wikiQueryService;
    private final CheckItemCatalog checkItemCatalog;

    public SchemeGeneratorService(LlmCallService llmCallService,
                                  WikiQueryService wikiQueryService,
                                  CheckItemCatalog checkItemCatalog) {
        this.llmCallService = llmCallService;
        this.wikiQueryService = wikiQueryService;
        this.checkItemCatalog = checkItemCatalog;
    }

    /**
     * 根据自然语言需求生成质检方案。
     *
     * @param requirement 用户的自然语言质检需求。
     * @return 通过白名单校验的结构化质检方案 + 来源（LLM 选中的 Wiki 页）。
     * @throws IllegalStateException LLM 调用失败时抛出（不降级）。
     */
    public SchemeResult generate(String requirement) {
        log.info("开始生成质检方案: requirement={}", preview(requirement));
        StopWatch stopWatch = new StopWatch("scheme-generate");
        stopWatch.start();

        // 1. 通过 WikiQueryService 获取与需求相关的 Wiki 页上下文（LLM 导航式，无向量检索）。
        //    复用 WikiQueryService 的两次 LLM 调用：选页 → 读页 → 答题。
        //    这里取 WikiQueryService.ask 返回的 sources 与 answer 作为方案上下文。
        var queryResult = wikiQueryService.ask(requirement);
        List<SourceRef> sources = queryResult.sources() == null ? List.of() : queryResult.sources();
        String context = buildContext(sources);
        log.info("方案上下文获取: sources={}, contextChars={}", sources.size(), context.length());

        // 2. 组装 prompt 并调用 LLM 生成结构化方案。
        String checkItemsText = checkItemCatalog.formatForPrompt();
        String prompt = buildSchemePrompt(requirement, context, checkItemsText);

        QualitySchemeResponse rawScheme = llmCallService.callEntity("方案生成", prompt, QualitySchemeResponse.class);

        log.info("LLM 原始生成: schemeName={}, 检查项数={}",
                rawScheme.schemeName(), rawScheme.checkItem() == null ? 0 : rawScheme.checkItem().size());

        // 3. 白名单校验、过滤非法项、补齐缺失参数。
        QualitySchemeResponse validated = validateAndFill(rawScheme);

        stopWatch.stop();
        log.info("方案生成完成: schemeName={}, 合法检查项={}, elapsedMs={}",
                validated.schemeName(),
                validated.checkItem() == null ? 0 : validated.checkItem().size(),
                stopWatch.getTotalTimeMillis());
        return new SchemeResult(validated, sources);
    }

    /**
     * 校验 checkCode 合法性，过滤非法项并补齐缺失参数。
     *
     * <p>这里是 prompt 之外的服务端保护层：模型即使输出了旧版 {@code params.data_name}、额外参数，
     * 或把字段列表输出成 JSON 数组，最终返回给前端和下游的结构也会被整理为当前约定的稳定格式。</p>
     */
    private QualitySchemeResponse validateAndFill(QualitySchemeResponse raw) {
        if (raw == null || raw.checkItem() == null || raw.checkItem().isEmpty()) {
            log.warn("LLM 生成的检查项列表为空");
            return new QualitySchemeResponse(
                    raw == null ? "未命名方案" : raw.schemeName(),
                    raw == null ? "" : raw.description(),
                    List.of());
        }

        List<QualitySchemeResponse.SchemeCheckItem> validItems = new ArrayList<>();
        List<String> invalidCodes = new ArrayList<>();

        for (QualitySchemeResponse.SchemeCheckItem item : raw.checkItem()) {
            String code = item.checkCode();
            if (code == null || !checkItemCatalog.isValid(code)) {
                log.warn("非法 checkCode 被过滤: {}", code);
                invalidCodes.add(code);
                continue;
            }
            CheckItemDto canonical = checkItemCatalog.get(code);
            // 用清单中的标准 checkName 覆盖，避免 LLM 写错名称。
            Map<String, Object> originalParams = item.params() == null ? Map.of() : item.params();
            String dataName = normalizeDataName(item.dataName(), originalParams);
            Map<String, Object> filledParams = new LinkedHashMap<>();

            // 只按白名单参数逐个取值，额外参数不透出。这样可以阻断 LLM 把 dataName、解释性字段或
            // 下游接口并不认识的键放进 params，避免执行阶段出现“看起来有值但平台不接收”的隐性错误。
            for (String paramName : canonical.paramNames()) {
                if (!originalParams.containsKey(paramName)) {
                    log.debug("补齐缺失参数: checkCode={}, param={}", code, paramName);
                    filledParams.put(paramName, null);
                } else {
                    filledParams.put(paramName, normalizeParamValue(originalParams.get(paramName)));
                }
            }
            logUnexpectedParams(code, canonical.paramNames(), originalParams);
            validItems.add(new QualitySchemeResponse.SchemeCheckItem(
                    code, canonical.checkName(), dataName, filledParams));
        }

        if (!invalidCodes.isEmpty()) {
            log.warn("被过滤的非法 checkCode: {}", invalidCodes);
        }
        return new QualitySchemeResponse(raw.schemeName(), raw.description(), validItems);
    }

    /**
     * 归一化图层名称字段。
     *
     * <p>新版 prompt 要求 LLM 输出顶层 {@code dataName}。为了兼容历史 prompt 或模型惯性，这里也会从
     * {@code params.dataName}/{@code params.data_name} 中兜底提取。提取后不会再把这些旧键写回 params，
     * 这样最终结构始终只有一处图层名。</p>
     */
    private String normalizeDataName(String dataName, Map<String, Object> params) {
        if (dataName != null && !dataName.isBlank()) {
            return dataName.trim();
        }
        Object camelValue = params.get("dataName");
        if (camelValue instanceof String camelText && !camelText.isBlank()) {
            return camelText.trim();
        }
        Object snakeValue = params.get("data_name");
        if (snakeValue instanceof String snakeText && !snakeText.isBlank()) {
            return snakeText.trim();
        }
        return null;
    }

    /**
     * 归一化规则参数值。
     *
     * <p>参考 prompt 明确要求 {@code fieldNames} 等字段列表用英文逗号分隔的字符串。实际结构化输出时，
     * LLM 有时会把它们生成为 JSON 数组；这里将数组统一拼接为字符串，避免下游执行接口收到不兼容类型。</p>
     */
    private Object normalizeParamValue(Object value) {
        if (value instanceof List<?> listValue) {
            return String.join(",", listValue.stream()
                    .map(String::valueOf)
                    .map(String::trim)
                    .filter(text -> !text.isEmpty())
                    .toList());
        }
        if (value instanceof String textValue) {
            return textValue.trim();
        }
        return value;
    }

    /**
     * 记录模型输出但当前检查项未声明的参数。
     *
     * <p>这些参数不会返回给前端。记录日志是为了后续调 prompt 时能看见模型偏离点，例如它是否仍在输出
     * 旧版 {@code data_name}，或是否把自然语言解释当成参数字段。</p>
     */
    private void logUnexpectedParams(String checkCode, List<String> expectedParamNames, Map<String, Object> params) {
        for (String paramName : params.keySet()) {
            if (!expectedParamNames.contains(paramName)
                    && !"dataName".equals(paramName)
                    && !"data_name".equals(paramName)) {
                log.debug("忽略未声明参数: checkCode={}, param={}", checkCode, paramName);
            }
        }
    }

    /**
     * 拼装方案上下文：使用 LLM 选中的 Wiki 页正文片段。
     */
    private String buildContext(List<SourceRef> sources) {
        if (sources.isEmpty()) {
            return "（未检索到相关规范条款，请先执行 Wiki 摄取）";
        }
        StringBuilder sb = new StringBuilder();
        for (SourceRef ref : sources) {
            sb.append("【").append(ref.title()).append("】");
            if (ref.preview() != null && !ref.preview().isBlank()) {
                sb.append(ref.preview());
            }
            sb.append("\n");
        }
        return sb.toString();
    }

    /**
     * 构建方案生成 prompt。
     */
    private String buildSchemePrompt(String requirement, String context, String checkItemsText) {
        return """
                你是实景三维质检方案编排专家。请根据「用户需求」与「时空数据规范上下文」，从「预定义检查项清单」中选择合适的检查项，生成结构化质检方案。
                
                ## 时空数据规范上下文
                以下是从 Wiki 知识库中检索到的与用户需求相关的规范条款，供你推断字段名、阈值等参数：
                %s
                
                ## 预定义检查项清单（生成的 checkCode 必须只能来自此清单）
                %s
                
                ## 用户需求
                %s
                
                ## 输出要求
                请输出符合下列规则的方案：
                1. schemeName：简洁名称，体现数据对象与检查重点（如"检测点数据坐标与编号质检方案"）。
                2. description：1-2 句描述方案目标与检查范围。
                3. checkItem：根据用户需求选择最匹配的检查项，遵循：
                   - checkCode 必须来自上述清单，且 checkName 与清单一致。
                   - dataName 填写用户需求中提到的图层名称（如"检测点"、"电杆检测线"，如果在时空数据规范上下文中能匹配到对应的英文名称，则使用其英文名称，如"检测点"的英文名称为"JCD","电杆检测线"的英文名称为"DG_CZTZX"），为顶层字段，不要放在 params 中。
                   - params 仅包含该检查项"规则参数"中声明的参数（不含 dataName），键名与参数名完全一致。
                   - 参数值推断依据：优先参考"时空数据规范上下文"（如规范中提到的字段名、坐标系、阈值），上下文不足时结合用户需求合理设定。
                   - fieldNames 参数为字段名列表（字符串，多个字段用英文逗号隔开,字段名称若有对应的英文代码，则使用其英文代码，如"检测点编号"的英文代码是"BH"）。
                   - 不要添加用户未提及的检查项；若用户需求与某检查项无关，则不要选入。
                4. 若用户需求中包含数值阈值（如"不超过0.5米"），请将其填入对应参数（如 threshold 或 min_length / min_area / min_angle）。
                
                请输出结构化结果，包含字段：schemeName(string)、description(string)、checkItem(数组，每项含 checkCode/checkName/dataName/params)。
                """.formatted(context, checkItemsText, requirement);
    }

    private String preview(String text) {
        if (text == null) {
            return "";
        }
        String compact = text.replaceAll("\\s+", " ").trim();
        return compact.length() <= 100 ? compact : compact.substring(0, 100) + "...";
    }

    /**
     * 方案生成结果（含方案与来源）。
     *
     * @param scheme  质检方案。
     * @param sources 方案生成时通过 LLM 导航式获取的规范来源（Wiki 页）。
     */
    public record SchemeResult(QualitySchemeResponse scheme, List<SourceRef> sources) {
    }
}
