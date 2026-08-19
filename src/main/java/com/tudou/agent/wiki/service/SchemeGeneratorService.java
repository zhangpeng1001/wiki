package com.tudou.agent.wiki.service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import com.tudou.agent.wiki.dto.CheckItemDto;
import com.tudou.agent.wiki.dto.QualitySchemeResponse;
import com.tudou.agent.wiki.dto.SourceRef;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.document.Document;
import org.springframework.stereotype.Service;
import org.springframework.util.StopWatch;

/**
 * 质检方案生成服务。
 *
 * <p>根据自然语言需求生成结构化质检方案：检索 Wiki 规范上下文 → 组装 prompt →
 * LLM 结构化输出 → 白名单校验与参数补齐。对应原 LlamaIndex 系统的
 * {@code scheme_generator.generate_scheme}。</p>
 *
 * <p>关键校验逻辑（保证下游可执行）：</p>
 * <ol>
 *   <li>checkCode 必须在 {@link CheckItemCatalog} 白名单中，非法项过滤并记录。</li>
 *   <li>用清单中的标准 checkName 覆盖模型输出，避免 LLM 写错名称。</li>
 *   <li>补齐检查项声明的所有必需参数（缺失补 null），保证下游拿到稳定键集合。</li>
 * </ol>
 */
@Service
public class SchemeGeneratorService {

    private static final Logger log = LoggerFactory.getLogger(SchemeGeneratorService.class);

    private final ChatClient chatClient;
    private final WikiIndexService wikiIndexService;
    private final SourceTracker sourceTracker;
    private final CheckItemCatalog checkItemCatalog;

    public SchemeGeneratorService(ChatClient chatClient, WikiIndexService wikiIndexService,
                                  SourceTracker sourceTracker, CheckItemCatalog checkItemCatalog) {
        this.chatClient = chatClient;
        this.wikiIndexService = wikiIndexService;
        this.sourceTracker = sourceTracker;
        this.checkItemCatalog = checkItemCatalog;
    }

    /**
     * 根据自然语言需求生成质检方案。
     *
     * @param requirement 用户的自然语言质检需求。
     * @param contextTopK 方案编排前检索的 Wiki 上下文条数。
     * @return 通过白名单校验的结构化质检方案。
     */
    public SchemeResult generate(String requirement, int contextTopK) {
        log.info("开始生成质检方案: requirement={}, contextTopK={}", preview(requirement), contextTopK);
        StopWatch stopWatch = new StopWatch("scheme-generate");
        stopWatch.start();

        // 1. 检索 Wiki 规范上下文，让 LLM 能推断字段名/阈值等。
        List<Document> docs = wikiIndexService.similaritySearch(requirement, contextTopK, null);
        String context = buildContext(docs);
        List<SourceRef> sources = sourceTracker.toSourceRefs(docs);
        log.info("方案上下文检索: contextChunks={}, sources={}", docs.size(), sources.size());

        // 2. 组装 prompt 并调用 LLM 生成结构化方案。
        String checkItemsText = checkItemCatalog.formatForPrompt();
        String prompt = buildSchemePrompt(requirement, context, checkItemsText);

        QualitySchemeResponse rawScheme;
        try {
            rawScheme = chatClient.prompt()
                    .user(prompt)
                    .call()
                    .entity(QualitySchemeResponse.class);
        } catch (Exception ex) {
            stopWatch.stop();
            log.error("LLM 方案生成调用失败: error={}, elapsedMs={}", ex.getMessage(), stopWatch.getTotalTimeMillis(), ex);
            throw new IllegalStateException("质检方案生成失败: " + ex.getMessage(), ex);
        }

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
            Map<String, Object> filledParams = new LinkedHashMap<>();
            if (item.params() != null) {
                filledParams.putAll(item.params());
            }
            // 补齐缺失的必需参数（值为 null），保证下游执行时不缺键。
            for (String paramName : canonical.paramNames()) {
                if (!filledParams.containsKey(paramName)) {
                    log.debug("补齐缺失参数: checkCode={}, param={}", code, paramName);
                    filledParams.put(paramName, null);
                }
            }
            validItems.add(new QualitySchemeResponse.SchemeCheckItem(
                    code, canonical.checkName(), filledParams));
        }

        if (!invalidCodes.isEmpty()) {
            log.warn("被过滤的非法 checkCode: {}", invalidCodes);
        }
        return new QualitySchemeResponse(raw.schemeName(), raw.description(), validItems);
    }

    /**
     * 拼装检索上下文，每条标注来源 Wiki 页。
     */
    private String buildContext(List<Document> docs) {
        if (docs.isEmpty()) {
            return "（未检索到相关规范条款）";
        }
        return docs.stream()
                .map(doc -> {
                    String title = String.valueOf(doc.getMetadata().getOrDefault("title", "未知Wiki页"));
                    return "【" + title + "】" + doc.getText().replace("\n", " ").trim();
                })
                .collect(Collectors.joining("\n"));
    }

    /**
     * 构建方案生成 prompt。
     */
    private String buildSchemePrompt(String requirement, String context, String checkItemsText) {
        return """
                你是实景三维质检方案编排专家。请根据「用户需求」与「时空数据规范上下文」，从「预定义检查项清单」中选择合适的检查项，生成结构化质检方案。

                ## 时空数据规范上下文
                以下是检索到的与用户需求相关的规范条款，供你推断字段名、阈值等参数：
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
                   - params 必须包含该检查项"参数名"列中声明的所有参数，键名与参数名完全一致。
                   - 参数值推断依据：优先参考"时空数据规范上下文"（如规范中提到的字段名、坐标系、阈值），上下文不足时结合用户需求合理设定。
                   - data_name 参数取用户需求中提到的数据对象中文名（如"检测点"、"检测线"）。
                   - fieldNames 参数为字段名列表（数组）。
                   - 不要添加用户未提及的检查项；若用户需求与某检查项无关，则不要选入。
                4. 若用户需求中包含数值阈值（如"不超过0.5米"），请将其填入对应参数（如 threshold 或 min_length / min_area / min_angle）。

                请输出结构化结果，包含字段：schemeName(string)、description(string)、checkItem(数组，每项含 checkCode/checkName/params)。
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
     * 方案生成结果（含方案与检索来源）。
     *
     * @param scheme  质检方案。
     * @param sources 方案生成时检索到的规范来源。
     */
    public record SchemeResult(QualitySchemeResponse scheme, List<SourceRef> sources) {
    }
}
