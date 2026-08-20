package com.tudou.agent.wiki.service;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

import com.tudou.agent.wiki.config.QualityWikiProperties;
import com.tudou.agent.wiki.dto.AnswerResponse;
import com.tudou.agent.wiki.dto.PageSelectResult;
import com.tudou.agent.wiki.dto.SourceRef;
import com.tudou.agent.wiki.dto.WikiPageInfo;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.stereotype.Service;
import org.springframework.util.StopWatch;

/**
 * LLM 导航式问答服务（替代旧 {@code QueryService}）。
 *
 * <p>纯 LLM Wiki 范式：不依赖向量检索，通过两次 LLM 调用实现导航式问答。</p>
 *
 * <p>流程：</p>
 * <ol>
 *   <li>扫描 {@code llm-wiki/} 获取全部页面列表（pageId + title + summary + category）。</li>
 *   <li>第一次 LLM 调用（结构化输出）：问题 + 全部页面标题/摘要列表 → 返回相关 pageId 列表。
 *       失败 → 直接抛异常（不降级）。</li>
 *   <li>读取选中页面的完整 Markdown 正文。</li>
 *   <li>第二次 LLM 调用：问题 + 选中页面正文 → 返回答案。
 *       失败 → 直接抛异常。</li>
 *   <li>返回 {@link AnswerResponse}（answer + sources = 选中的 Wiki 页）。</li>
 * </ol>
 *
 * <p>来源追踪：sources = LLM 选中的 Wiki 页（pageId/title/category/partNumber），不再依赖向量 score。</p>
 *
 * <p>无 Wiki 页时返回提示"请先执行摄取"（这是状态检查，不是 LLM 降级）。</p>
 */
@Service
public class WikiQueryService {

    private static final Logger log = LoggerFactory.getLogger(WikiQueryService.class);

    /**
     * 第一次 LLM 选页时，单页摘要的最大长度，避免 prompt 过长。
     */
    private static final int SUMMARY_LIMIT = 120;

    /**
     * 第二次 LLM 答题时，单页正文的最大长度，避免上下文溢出。
     */
    private static final int PAGE_BODY_LIMIT = 8000;

    /**
     * LLM 选中页面的最大数量上限，防止选过多导致第二次调用 prompt 过长。
     */
    private static final int MAX_SELECTED_PAGES = 5;

    private final ChatClient chatClient;
    private final QualityWikiProperties properties;
    private final LlmCallService llmCallService;
    private final WikiIndexGenerateService wikiIndexGenerateService;

    public WikiQueryService(ChatClient chatClient,
                            QualityWikiProperties properties,
                            LlmCallService llmCallService,
                            WikiIndexGenerateService wikiIndexGenerateService) {
        this.chatClient = chatClient;
        this.properties = properties;
        this.llmCallService = llmCallService;
        this.wikiIndexGenerateService = wikiIndexGenerateService;
    }

    /**
     * LLM 导航式问答。
     *
     * @param question 用户问题。
     * @return 答案 + 来源（选中的 Wiki 页）。
     */
    public AnswerResponse ask(String question) {
        log.info("问答开始: question={}", preview(question));
        StopWatch stopWatch = new StopWatch("wiki-query");
        stopWatch.start();

        // 1. 获取页面列表。
        List<WikiPageInfo> pages = wikiIndexGenerateService.listWikiPages();
        if (pages.isEmpty()) {
            stopWatch.stop();
            log.warn("没有 Wiki 页面，提示用户先摄取");
            return new AnswerResponse("当前没有已编译的 Wiki 知识页面，请先执行摄取后再提问。", List.of());
        }

        // 2. 第一次 LLM 调用：选页。
        PageSelectResult selectResult = selectPages(question, pages);
        List<String> selectedIds = selectResult.selectedPageIds() == null
                ? List.of() : selectResult.selectedPageIds();
        if (selectedIds.isEmpty()) {
            stopWatch.stop();
            log.warn("LLM 未选中任何页面: reason={}", selectResult.reason());
            return new AnswerResponse(
                    "未能在 Wiki 中找到与该问题相关的页面。" + selectResult.reason(),
                    List.of());
        }

        // 3. 读取选中页面正文 + 构造来源。
        List<SourceRef> sources = new ArrayList<>();
        StringBuilder context = new StringBuilder();
        for (int i = 0; i < selectedIds.size() && i < MAX_SELECTED_PAGES; i++) {
            String pageId = selectedIds.get(i);
            WikiPageInfo info = findPage(pageId, pages);
            String body = wikiIndexGenerateService.readPageBody(pageId);
            if (body == null || body.isBlank()) {
                log.warn("选中页面正文为空，跳过: pageId={}", pageId);
                continue;
            }
            if (body.length() > PAGE_BODY_LIMIT) {
                body = body.substring(0, PAGE_BODY_LIMIT);
            }
            context.append("### ").append(info.title()).append("\n")
                    .append(body).append("\n\n");
            sources.add(new SourceRef(
                    i + 1, pageId, info.title(), null, info.path(),
                    info.partNumber(), null, preview(body, 200)));
        }

        if (context.length() == 0) {
            stopWatch.stop();
            log.warn("选中页面正文均为空");
            return new AnswerResponse("选中的 Wiki 页面内容均为空，请检查 Wiki 是否完整。", sources);
        }

        // 4. 第二次 LLM 调用：答题。
        String answer = generateAnswer(question, context.toString(), sources);

        stopWatch.stop();
        log.info("问答完成: answerChars={}, sources={}, elapsedMs={}",
                answer.length(), sources.size(), stopWatch.getTotalTimeMillis());
        return new AnswerResponse(answer, sources);
    }

    /**
     * 准备流式问答上下文（选页 + 读页），供 Controller 在独立线程中流式生成答案。
     *
     * @param question 用户问题。
     * @return 流式问答上下文（页面正文 + 来源）。
     */
    public StreamContext prepareStream(String question) {
        StopWatch stopWatch = new StopWatch("wiki-stream-prepare");
        stopWatch.start();
        log.info("流式问答准备开始: question={}", preview(question));

        List<WikiPageInfo> pages = wikiIndexGenerateService.listWikiPages();
        if (pages.isEmpty()) {
            stopWatch.stop();
            log.warn("没有 Wiki 页面，流式问答返回提示");
            return new StreamContext("", List.of(),
                    "当前没有已编译的 Wiki 知识页面，请先执行摄取后再提问。");
        }

        PageSelectResult selectResult = selectPages(question, pages);
        List<String> selectedIds = selectResult.selectedPageIds() == null
                ? List.of() : selectResult.selectedPageIds();
        if (selectedIds.isEmpty()) {
            stopWatch.stop();
            return new StreamContext("", List.of(),
                    "未能在 Wiki 中找到与该问题相关的页面。" + selectResult.reason());
        }

        List<SourceRef> sources = new ArrayList<>();
        StringBuilder context = new StringBuilder();
        for (int i = 0; i < selectedIds.size() && i < MAX_SELECTED_PAGES; i++) {
            String pageId = selectedIds.get(i);
            WikiPageInfo info = findPage(pageId, pages);
            String body = wikiIndexGenerateService.readPageBody(pageId);
            if (body == null || body.isBlank()) {
                continue;
            }
            if (body.length() > PAGE_BODY_LIMIT) {
                body = body.substring(0, PAGE_BODY_LIMIT);
            }
            context.append("### ").append(info.title()).append("\n")
                    .append(body).append("\n\n");
            sources.add(new SourceRef(
                    i + 1, pageId, info.title(), null, info.path(),
                    info.partNumber(), null, preview(body, 200)));
        }

        stopWatch.stop();
        log.info("流式问答上下文准备完成: sources={}, contextChars={}, elapsedMs={}",
                sources.size(), context.length(), stopWatch.getTotalTimeMillis());
        return new StreamContext(context.toString(), sources, null);
    }

    /**
     * 流式生成答案，逐 token 回调。
     *
     * @param ctx      prepareStream 返回的上下文。
     * @param tokenConsumer 接收 token 的回调。
     */
    public void streamAnswer(StreamContext ctx, Consumer<String> tokenConsumer) {
        if (ctx.fallbackMessage() != null && !ctx.fallbackMessage().isBlank()) {
            tokenConsumer.accept(ctx.fallbackMessage());
            return;
        }
        if (ctx.context().isBlank()) {
            tokenConsumer.accept("选中的 Wiki 页面内容均为空，请检查 Wiki 是否完整。");
            return;
        }

        log.info("流式生成答案开始: contextChars={}, sources={}",
                ctx.context().length(), ctx.sources().size());
        StopWatch sw = new StopWatch("llm-stream-answer");
        sw.start();
        try {
            String prompt = buildAnswerPrompt("", ctx.context(), ctx.sources(), true);
            // Flux<String> 没有 forEach(Consumer)，使用 toIterable() 阻塞式迭代，
            // 保证 token 顺序推送至 SSE，且异常能被外层 try/catch 捕获（不降级）。
            chatClient.prompt().user(prompt).stream().content()
                    .toIterable().forEach(tokenConsumer);
            sw.stop();
            log.info("流式生成答案完成: elapsedMs={}", sw.getTotalTimeMillis());
        } catch (Exception ex) {
            sw.stop();
            log.error("流式生成答案失败: error={}", ex.getMessage(), ex);
            throw new IllegalStateException("流式生成答案失败（不降级）: " + ex.getMessage(), ex);
        }
    }

    /**
     * 第一次 LLM 调用：根据问题 + 页面标题/摘要列表选择相关页面。
     */
    private PageSelectResult selectPages(String question, List<WikiPageInfo> pages) {
        StringBuilder pagesList = new StringBuilder();
        for (int i = 0; i < pages.size(); i++) {
            WikiPageInfo p = pages.get(i);
            String summary = p.summary() == null ? "" : p.summary();
            if (summary.length() > SUMMARY_LIMIT) {
                summary = summary.substring(0, SUMMARY_LIMIT);
            }
            pagesList.append("- pageId: ").append(p.id())
                    .append(" | title: ").append(p.title())
                    .append(" | category: ").append(p.category())
                    .append(p.partNumber() != null ? " | part: " + p.partNumber() : "")
                    .append(" | summary: ").append(summary)
                    .append("\n");
        }

        String prompt = """
                你是实景三维质检规范知识库的导航器。请根据「用户问题」，从下方「Wiki 页面列表」中选择最相关的页面（最多 %d 个），
                以便后续读取这些页面的完整正文生成答案。

                ## 选择规则
                1. 优先选择标题/摘要明显与问题相关的页面。
                2. 不要选择明显无关的页面。
                3. 选择范围控制在 1~%d 个，宁少勿多。
                4. 若所有页面均与问题无关，返回空列表并在 reason 中说明。

                ## 用户问题
                %s

                ## Wiki 页面列表
                %s

                请输出结构化结果，包含字段：
                - selected_page_ids: 字符串数组，选中的 pageId 列表
                - reason: 字符串，选择理由（简短说明）
                """.formatted(MAX_SELECTED_PAGES, MAX_SELECTED_PAGES, question, pagesList);

        log.debug("调用 LLM 选页: promptChars={}", prompt.length());
        PageSelectResult result = llmCallService.callEntity("Wiki 选页", prompt, PageSelectResult.class);
        log.info("LLM 选页完成: selected={}, reason={}",
                result.selectedPageIds() == null ? 0 : result.selectedPageIds().size(),
                result.reason());
        return result;
    }

    /**
     * 第二次 LLM 调用：基于选中页面正文生成答案。
     */
    private String generateAnswer(String question, String context, List<SourceRef> sources) {
        String prompt = buildAnswerPrompt(question, context, sources, false);
        log.debug("调用 LLM 答题: question={}, promptChars={}", preview(question), prompt.length());
        return llmCallService.call("Wiki 答题", prompt);
    }

    /**
     * 构造答题 prompt。
     *
     * @param streamMode 是否为流式模式（流式模式 question 在外层拼接）。
     */
    private String buildAnswerPrompt(String question, String context,
                                      List<SourceRef> sources, boolean streamMode) {
        String questionLine = streamMode ? "" : "## 用户问题\n" + question + "\n\n";
        return """
                你是实景三维质检规范知识库助手。请基于下方「Wiki 知识页内容」回答用户问题。

                ## 回答规则
                1. 答案必须严格基于「Wiki 知识页内容」，不得编造。
                2. 若内容不足以回答问题，明确说明"Wiki 中暂无相关信息"。
                3. 回答简洁、专业，适合质检业务人员阅读。
                4. 涉及具体条款/字段/阈值时，引用对应的 Wiki 页面（如"见第2部分 检测点"）。

                %s## Wiki 知识页内容
                %s
                """.formatted(questionLine, context);
    }

    /**
     * 根据 pageId 在页面列表中查找页面信息。
     */
    private WikiPageInfo findPage(String pageId, List<WikiPageInfo> pages) {
        for (WikiPageInfo p : pages) {
            if (p.id().equals(pageId)) {
                return p;
            }
        }
        // 未找到时返回一个最小化对象，避免 NPE。
        return new WikiPageInfo(pageId, pageId, "unknown", pageId, "", 0, null, null);
    }

    /**
     * 文本预览（截断到 maxLength 字符）。
     */
    private String preview(String text, int maxLength) {
        if (text == null) {
            return "";
        }
        String compact = text.replaceAll("\\s+", " ").trim();
        if (compact.length() <= maxLength) {
            return compact;
        }
        return compact.substring(0, maxLength) + "...";
    }

    /**
     * 文本预览（默认 100 字符）。
     */
    private String preview(String text) {
        return preview(text, 100);
    }

    /**
     * 流式问答上下文。
     *
     * @param context 选中页面正文拼接的上下文。
     * @param sources 来源（选中的 Wiki 页）。
     * @param fallbackMessage 当无 Wiki 页或无选中页时的提示消息；非空时直接作为答案返回。
     */
    public record StreamContext(String context, List<SourceRef> sources, String fallbackMessage) {
    }
}
