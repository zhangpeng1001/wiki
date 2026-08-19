package com.tudou.agent.wiki.service;

import java.util.List;
import java.util.stream.Collectors;

import com.tudou.agent.wiki.dto.AnswerResponse;
import com.tudou.agent.wiki.dto.SourceRef;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.document.Document;
import org.springframework.stereotype.Service;
import org.springframework.util.StopWatch;

/**
 * RAG 问答服务。
 *
 * <p>基于已编译的 Wiki 知识库做问答：检索相关 Wiki chunk → 拼装上下文 → ChatClient 合成答案 →
 * 来源追踪。对应原 LlamaIndex 系统的 {@code query_engine} + {@code web.quickstart}。</p>
 *
 * <p>与传统 RAG 的区别：检索对象是 LLM 已编译的结构化 Wiki 页面而非原始 PDF 片段，
 * 答案基于已综合的知识生成，并通过 SourceRef 双重溯源（Wiki 页 + 原 PDF）。</p>
 */
@Service
public class QueryService {

    private static final Logger log = LoggerFactory.getLogger(QueryService.class);

    private final ChatClient chatClient;
    private final WikiIndexService wikiIndexService;
    private final SourceTracker sourceTracker;

    public QueryService(ChatClient chatClient, WikiIndexService wikiIndexService,
                        SourceTracker sourceTracker) {
        this.chatClient = chatClient;
        this.wikiIndexService = wikiIndexService;
        this.sourceTracker = sourceTracker;
    }

    /**
     * RAG 问答：检索 Wiki + LLM 合成 + 来源追踪。
     *
     * @param question 用户问题。
     * @param topK     检索条数。
     * @return 含答案与来源的响应。
     */
    public AnswerResponse ask(String question, int topK) {
        log.info("RAG 问答开始: question={}, topK={}", preview(question), topK);
        StopWatch stopWatch = new StopWatch("rag-ask");
        stopWatch.start();

        // 1. 检索相关 Wiki chunk。
        List<Document> docs = wikiIndexService.similaritySearch(question, topK, null);
        if (docs.isEmpty()) {
            stopWatch.stop();
            log.warn("检索无结果，返回兜底提示: question={}", preview(question));
            return new AnswerResponse("未检索到相关的质检规范知识，请先执行 Wiki 摄取或调整问题。", List.of());
        }

        // 2. 拼装上下文（含来源标注）。
        String context = buildContext(docs);

        // 3. 调用 LLM 合成答案。
        String answer = synthesize(question, context);

        // 4. 来源追踪。
        List<SourceRef> sources = sourceTracker.toSourceRefs(docs);

        stopWatch.stop();
        log.info("RAG 问答完成: answerChars={}, sourceCount={}, elapsedMs={}",
                answer.length(), sources.size(), stopWatch.getTotalTimeMillis());
        log.debug("答案预览: {}", preview(answer));
        return new AnswerResponse(answer, sources);
    }

    /**
     * 流式问答：返回 ChatClient 的流式响应，由控制器转为 SSE。
     *
     * <p>本方法不等待完整答案，控制器通过回调逐 token 推送给前端。</p>
     *
     * @param question 用户问题。
     * @param topK     检索条数。
     * @return 上下文与来源，供控制器执行流式调用。
     */
    public RagContext prepareStream(String question, int topK) {
        log.info("流式问答准备: question={}, topK={}", preview(question), topK);
        List<Document> docs = wikiIndexService.similaritySearch(question, topK, null);
        String context = buildContext(docs);
        List<SourceRef> sources = sourceTracker.toSourceRefs(docs);
        return new RagContext(question, context, sources);
    }

    /**
     * 用流式方式调用 ChatClient，逐 token 回调。
     *
     * <p>ChatClient 的 stream() 返回 reactor Flux，这里通过 subscribe 消费每个 token，
     * 由调用方（控制器）在合适的线程中处理。</p>
     *
     * @param ctx      问答上下文。
     * @param consumer 每个 token 的回调。
     */
    public void streamAnswer(RagContext ctx, java.util.function.Consumer<String> consumer) {
        String prompt = buildRagPrompt(ctx.question(), ctx.context());
        log.info("开始流式生成: question={}", preview(ctx.question()));
        chatClient.prompt()
                .user(prompt)
                .stream()
                .content()
                .subscribe(consumer);
    }

    /**
     * 拼装检索上下文，每条标注来源文件名。
     */
    private String buildContext(List<Document> docs) {
        return docs.stream()
                .map(doc -> {
                    String fileName = String.valueOf(doc.getMetadata().getOrDefault("file_name", "未知Wiki页"));
                    String title = String.valueOf(doc.getMetadata().getOrDefault("title", fileName));
                    return "【来源：" + title + "（" + fileName + "）】\n" + doc.getText();
                })
                .collect(Collectors.joining("\n\n---\n\n"));
    }

    /**
     * 调用 LLM 合成答案（非流式）。
     */
    private String synthesize(String question, String context) {
        String prompt = buildRagPrompt(question, context);
        StopWatch sw = new StopWatch("llm-synthesize");
        sw.start();
        String answer = chatClient.prompt().user(prompt).call().content();
        sw.stop();
        log.info("LLM 合成完成: answerChars={}, elapsedMs={}",
                answer == null ? 0 : answer.length(), sw.getTotalTimeMillis());
        return answer == null ? "" : answer;
    }

    /**
     * 构建 RAG prompt：强调按 Wiki 知识作答并标注来源。
     */
    private String buildRagPrompt(String question, String context) {
        return """
                你是实景三维质检规范知识库助手。请根据下方「Wiki 知识库内容」回答用户问题。

                ## 回答要求
                1. 答案必须基于「Wiki 知识库内容」，不得编造。
                2. 内容不足时如实说明，不要臆测。
                3. 语言简洁客观，适合质检业务人员阅读。
                4. 如涉及具体规范条款，可在答案末尾标注来源（如"见第2部分 检测点"）。

                ## Wiki 知识库内容
                %s

                ## 用户问题
                %s
                """.formatted(context, question);
    }

    private String preview(String text) {
        if (text == null) {
            return "";
        }
        String compact = text.replaceAll("\\s+", " ").trim();
        return compact.length() <= 100 ? compact : compact.substring(0, 100) + "...";
    }

    /**
     * RAG 问答上下文（供流式问答复用检索结果与来源）。
     */
    public record RagContext(String question, String context, List<SourceRef> sources) {
    }
}
