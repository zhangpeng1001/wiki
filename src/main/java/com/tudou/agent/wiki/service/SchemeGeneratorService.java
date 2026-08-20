package com.tudou.agent.wiki.service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.tudou.agent.wiki.dto.CheckItemDto;
import com.tudou.agent.wiki.dto.PageSelectResult;
import com.tudou.agent.wiki.dto.QualitySchemeResponse;
import com.tudou.agent.wiki.dto.SourceRef;
import com.tudou.agent.wiki.dto.WikiPageInfo;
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
 * <p>改造后不再依赖向量检索，方案生成在本服务内完成专用的 LLM 导航式上下文准备：
 * 选页 → 读页 → 抽取方案相关正文。这里刻意不复用 {@link WikiQueryService#ask(String)}，因为问答链路会额外
 * 触发一次“答题”模型调用，而方案生成只需要规范上下文和来源页。</p>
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

    /**
     * 选页阶段展示给 LLM 的单页摘要最大长度。
     *
     * <p>摘要太长会稀释页面标题、分类和部分编号这些更稳定的导航信号；保留 160 字左右通常足够让模型判断
     * 用户需求应落到哪一个规范部分或主题页。</p>
     */
    private static final int SUMMARY_LIMIT = 160;

    /**
     * 方案生成最多读取的 Wiki 页面数。
     *
     * <p>方案编排通常围绕一个数据对象和少量横向主题展开，限制页数可以避免把无关规范塞进 prompt，降低模型
     * 因看到太多能力而“顺手添加检查项”的概率。</p>
     */
    private static final int MAX_SELECTED_PAGES = 5;

    /**
     * 单个 Wiki 页面进入方案 prompt 的正文上限。
     *
     * <p>该上限用于控制总 prompt 规模。真正截断前会优先保留字段、属性、质量、精度、坐标等章节，避免只截到
     * 页面开头的适用范围而遗漏字段表。</p>
     */
    private static final int SCHEME_PAGE_BODY_LIMIT = 6000;

    /**
     * 每个 Wiki 页面开头固定保留的字符数。
     *
     * <p>页面开头通常包含数据集命名、图层结构和对象定义，这些信息对 dataName 推断很关键；后续再拼接重点章节。</p>
     */
    private static final int SCHEME_PAGE_HEAD_LIMIT = 1200;

    /**
     * 返回给前端来源预览的长度。
     *
     * <p>来源预览只是展示和排查用途，不承担方案生成上下文职责，因此保持较短，避免响应体过大。</p>
     */
    private static final int SOURCE_PREVIEW_LIMIT = 200;

    private final LlmCallService llmCallService;
    private final WikiIndexGenerateService wikiIndexGenerateService;
    private final CheckItemCatalog checkItemCatalog;

    public SchemeGeneratorService(LlmCallService llmCallService,
                                  WikiIndexGenerateService wikiIndexGenerateService,
                                  CheckItemCatalog checkItemCatalog) {
        this.llmCallService = llmCallService;
        this.wikiIndexGenerateService = wikiIndexGenerateService;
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

        // 1. 方案生成只需要“选页 + 读页”的规范上下文，不需要问答服务的“答题”模型调用。
        //    因此这里在本类中准备专用上下文，避免影响 WikiQueryService.ask 的既有问答业务语义。
        SchemeContext schemeContext = prepareSchemeContext(requirement);
        List<SourceRef> sources = schemeContext.sources();
        String context = schemeContext.context();
        log.info("方案上下文获取: sources={}, contextChars={}", sources.size(), context.length());

        // 2. 组装 prompt 并调用 LLM 生成结构化方案。
        String checkItemsText = checkItemCatalog.formatForPrompt();
        String prompt = buildSchemePrompt(requirement, context, checkItemsText);

        QualitySchemeResponse rawScheme = llmCallService.callEntity("方案生成", prompt, QualitySchemeResponse.class);
        if (rawScheme == null) {
            throw new IllegalStateException("方案生成 LLM 返回空结构，无法继续校验和补齐参数");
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
     * 为方案生成准备 Wiki 规范上下文。
     *
     * <p>该方法是方案编排专用链路：先让 LLM 根据页面标题和摘要选择相关 Wiki 页面，再读取页面正文并抽取
     * 字段、属性、质量、精度等对参数生成真正有用的章节。这样既保留 LLM 导航式的灵活性，又不会像问答服务那样
     * 多进行一次“答案生成”调用。</p>
     *
     * @param requirement 用户自然语言质检需求。
     * @return 方案上下文正文和来源页列表。
     */
    private SchemeContext prepareSchemeContext(String requirement) {
        List<WikiPageInfo> pages = wikiIndexGenerateService.listWikiPages();
        if (pages.isEmpty()) {
            throw new IllegalStateException("当前没有已编译的 Wiki 知识页面，请先执行 Wiki 摄取后再生成质检方案");
        }

        PageSelectResult selectResult = selectSchemePages(requirement, pages);
        List<String> selectedIds = selectResult == null || selectResult.selectedPageIds() == null
                ? List.of() : selectResult.selectedPageIds();
        if (selectedIds.isEmpty()) {
            String reason = selectResult == null || selectResult.reason() == null ? "" : selectResult.reason();
            throw new IllegalStateException("未能在 Wiki 中找到与方案需求相关的规范页面。" + reason);
        }

        List<SourceRef> sources = new ArrayList<>();
        StringBuilder context = new StringBuilder();
        int position = 1;

        for (String pageId : selectedIds) {
            if (position > MAX_SELECTED_PAGES) {
                break;
            }
            WikiPageInfo info = findPage(pageId, pages);
            if (info == null) {
                log.warn("方案上下文选中了不存在的 Wiki 页面，已跳过: pageId={}", pageId);
                continue;
            }

            String body = wikiIndexGenerateService.readPageBody(pageId);
            if (body == null || body.isBlank()) {
                log.warn("方案上下文选中页面正文为空，已跳过: pageId={}", pageId);
                continue;
            }

            String usefulBody = extractSchemeRelevantBody(body);
            context.append("### 来源").append(position).append("：").append(info.title()).append("\n")
                    .append("pageId: ").append(pageId).append("\n")
                    .append(usefulBody).append("\n\n");
            sources.add(new SourceRef(
                    position, pageId, info.title(), null, info.path(),
                    info.partNumber(), null, preview(body, SOURCE_PREVIEW_LIMIT)));
            position++;
        }

        if (context.isEmpty()) {
            throw new IllegalStateException("选中的 Wiki 页面内容均为空，请检查 Wiki 摄取结果是否完整");
        }
        return new SchemeContext(context.toString(), sources);
    }

    /**
     * 方案上下文选页。
     *
     * <p>与通用问答选页不同，这里的目标不是直接回答用户问题，而是找到最适合支撑方案参数生成的规范页。
     * 因此 prompt 会强调字段表、图层命名、质量要求、坐标/精度和值域约束，避免模型只选到概述性页面。</p>
     */
    private PageSelectResult selectSchemePages(String requirement, List<WikiPageInfo> pages) {
        String prompt = buildSchemePageSelectPrompt(requirement, pages);
        log.debug("调用 LLM 选择方案上下文页面: promptChars={}", prompt.length());
        PageSelectResult result = llmCallService.callEntity("方案上下文选页", prompt, PageSelectResult.class);
        log.info("方案上下文选页完成: selected={}, reason={}",
                result == null || result.selectedPageIds() == null ? 0 : result.selectedPageIds().size(),
                result == null ? null : result.reason());
        return result;
    }

    /**
     * 构建方案上下文选页 prompt。
     *
     * <p>页面列表只放标题、分类、部分编号和短摘要，不放完整正文；完整正文会在选页后按 pageId 读取。这样可以把
     * 第一次 LLM 调用控制成“导航决策”，而不是提前消耗大量 token。</p>
     */
    private String buildSchemePageSelectPrompt(String requirement, List<WikiPageInfo> pages) {
        StringBuilder pagesList = new StringBuilder();
        for (WikiPageInfo page : pages) {
            String summary = page.summary() == null ? "" : page.summary().replaceAll("\\s+", " ").trim();
            if (summary.length() > SUMMARY_LIMIT) {
                summary = summary.substring(0, SUMMARY_LIMIT) + "...";
            }
            pagesList.append("- pageId: ").append(page.id())
                    .append(" | title: ").append(page.title())
                    .append(" | category: ").append(page.category())
                    .append(page.partNumber() != null ? " | part: " + page.partNumber() : "")
                    .append(" | summary: ").append(summary)
                    .append("\n");
        }

        return """
                你是实景三维质检方案生成的 Wiki 导航器。请根据「用户质检需求」，从「Wiki 页面列表」中选择最适合支撑方案生成的页面，最多选择 %d 个。

                ## 选择目标
                选择能够帮助后续生成 checkCode、dataName 和 params 的规范页面，尤其关注：
                1. 用户提到的数据对象、图层、数据集或规范部分。
                2. 字段表、字段英文代码、字段长度、小数位、必填性、值域、时间格式。
                3. 质量要求、坐标系、投影、精度、阈值、完整性和一致性约束。
                4. 若来源页和主题页都相关，优先选择来源页；主题页只作为跨文档概念补充。

                ## 选择规则
                1. 只选择与用户需求直接相关的页面，宁少勿多。
                2. 若用户明确提到“检测点”“检测线”“高精度栅格”等对象，应优先选择对应规范部分的 sources 页面。
                3. 若所有页面都无法支撑该质检需求，返回空列表，并在 reason 中说明原因。
                4. selected_page_ids 必须逐字使用页面列表中的 pageId，不要改写、翻译或编造 pageId。

                ## 用户质检需求
                %s

                ## Wiki 页面列表
                %s

                请输出结构化结果，包含字段：
                - selected_page_ids: 字符串数组，选中的 pageId 列表
                - reason: 字符串，简短说明选择依据
                """.formatted(MAX_SELECTED_PAGES, requirement, pagesList);
    }

    /**
     * 从完整 Wiki 页面中抽取适合方案生成的正文。
     *
     * <p>多数 Wiki 来源页开头是适用范围和数据组织，字段表、质量要求、精度要求往往在中后段。如果简单截取前
     * 200 字或固定开头，模型很容易拿不到字段英文名和参数约束。这里采用“保留页首 + 提取重点章节”的方式，
     * 既保留图层/数据集命名，又尽量把字段、属性和质量要求带入方案 prompt。</p>
     */
    private String extractSchemeRelevantBody(String body) {
        String normalized = body == null ? "" : body.trim();
        if (normalized.length() <= SCHEME_PAGE_BODY_LIMIT) {
            return normalized;
        }

        String head = normalized.substring(0, Math.min(SCHEME_PAGE_HEAD_LIMIT, normalized.length()));
        String importantSections = extractImportantSections(normalized);
        String merged = importantSections.isBlank() ? head : head + "\n\n" + importantSections;
        return truncate(merged, SCHEME_PAGE_BODY_LIMIT);
    }

    /**
     * 提取字段、属性、质量和精度相关章节。
     *
     * <p>Wiki 页面是 Markdown 结构，按标题切分比按固定字符窗口更稳定。标题中包含业务关键词的章节会被完整
     * 收集；如果后续 Wiki 编译模板调整，只要章节标题仍保留这些业务词，方案上下文就能继续命中关键内容。</p>
     */
    private String extractImportantSections(String body) {
        String[] lines = body.split("\\R");
        StringBuilder result = new StringBuilder();
        StringBuilder currentSection = new StringBuilder();
        boolean currentImportant = false;

        for (String line : lines) {
            if (isMarkdownHeading(line)) {
                appendImportantSection(result, currentSection, currentImportant);
                currentSection.setLength(0);
                currentImportant = isImportantHeading(line);
            }
            currentSection.append(line).append("\n");
        }
        appendImportantSection(result, currentSection, currentImportant);
        return result.toString().trim();
    }

    /**
     * 判断一行是否是 Markdown 标题。
     */
    private boolean isMarkdownHeading(String line) {
        String trimmed = line == null ? "" : line.trim();
        return trimmed.startsWith("#");
    }

    /**
     * 判断标题章节是否应优先进入方案上下文。
     *
     * <p>这些关键词覆盖方案参数生成最依赖的信息：字段名、字段长度、小数位、必填性、值域、坐标系和质量约束。
     * 只根据标题做判断，是为了避免正文里偶然出现关键词导致整页都被重复加入。</p>
     */
    private boolean isImportantHeading(String heading) {
        String text = heading == null ? "" : heading;
        return text.contains("字段")
                || text.contains("属性")
                || text.contains("质量")
                || text.contains("精度")
                || text.contains("坐标")
                || text.contains("时空基准")
                || text.contains("数据组织")
                || text.contains("图层")
                || text.contains("值域")
                || text.contains("约束")
                || text.contains("检查");
    }

    /**
     * 追加一个命中的重点章节。
     */
    private void appendImportantSection(StringBuilder result, StringBuilder section, boolean important) {
        if (important && !section.isEmpty()) {
            result.append(section).append("\n");
        }
    }

    /**
     * 根据 pageId 在页面列表中查找页面信息。
     *
     * <p>选页结果来自 LLM，必须重新回到服务端页面列表中校验，避免模型输出不存在的 pageId 导致路径读取异常。</p>
     */
    private WikiPageInfo findPage(String pageId, List<WikiPageInfo> pages) {
        if (pageId == null || pageId.isBlank()) {
            return null;
        }
        for (WikiPageInfo page : pages) {
            if (page.id().equals(pageId.trim())) {
                return page;
            }
        }
        return null;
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
                   - dataName 填写用户需求中提到的图层或数据集名称；若上下文明确给出中文名称对应的英文代码或数据集命名，则使用上下文中的英文代码；若无法确认英文代码，则保留用户原始名称，不要自行编造。
                   - params 仅包含该检查项"规则参数"中声明的参数（不含 dataName），键名与参数名完全一致。
                   - 参数值推断依据：优先参考"时空数据规范上下文"；若上下文和用户需求都无法确认字段名、字段长度、小数位、值域、日期范围或阈值，则该参数填 null，不要猜测。
                   - fieldNames 参数为字段名列表（字符串，多个字段用英文逗号隔开）；字段名称若在上下文中有明确英文代码，则使用该英文代码，否则使用用户原始中文字段名。
                   - fieldLengths、fieldScales、fieldTypes、fieldValues 等多值参数必须与 fieldNames 的字段顺序一一对应。
                   - 不要添加用户未提及的检查项；若用户需求与某检查项无关，则不要选入。
                4. 若用户需求中包含数值阈值（如"不超过0.5米"），请将其填入对应参数（如 threshold 或 min_length / min_area / min_angle）。
                5. 输出只允许包含结构化结果字段，不要输出解释、Markdown、代码块或额外字段。
                
                请输出结构化结果，包含字段：schemeName(string)、description(string)、checkItem(数组，每项含 checkCode/checkName/dataName/params)。
                """.formatted(context, checkItemsText, requirement);
    }

    /**
     * 文本预览（默认 100 字符）。
     */
    private String preview(String text) {
        return preview(text, 100);
    }

    /**
     * 文本预览（截断到 maxLength 字符）。
     *
     * <p>日志和来源预览只需要帮助定位，不应把完整用户需求或大段规范正文打到日志里。</p>
     */
    private String preview(String text, int maxLength) {
        if (text == null) {
            return "";
        }
        String compact = text.replaceAll("\\s+", " ").trim();
        return compact.length() <= maxLength ? compact : compact.substring(0, maxLength) + "...";
    }

    /**
     * 截断文本并标注截断状态。
     */
    private String truncate(String text, int maxLength) {
        if (text == null || text.length() <= maxLength) {
            return text == null ? "" : text;
        }
        return text.substring(0, maxLength) + "\n...（本页方案上下文已按长度上限截断）";
    }

    /**
     * 方案生成上下文。
     *
     * @param context 进入方案生成 prompt 的 Wiki 正文片段。
     * @param sources 被选中的 Wiki 来源页，供接口结果或日志追踪使用。
     */
    private record SchemeContext(String context, List<SourceRef> sources) {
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
