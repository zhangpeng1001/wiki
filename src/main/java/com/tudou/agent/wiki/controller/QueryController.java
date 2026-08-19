package com.tudou.agent.wiki.controller;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Map;

import com.tudou.agent.wiki.config.QualityWikiProperties;
import com.tudou.agent.wiki.dto.AnswerResponse;
import com.tudou.agent.wiki.dto.QuestionRequest;
import com.tudou.agent.wiki.dto.RetrieveByPartRequest;
import com.tudou.agent.wiki.dto.RetrieveRequest;
import com.tudou.agent.wiki.dto.RetrieveResponse;
import com.tudou.agent.wiki.dto.SummaryResponse;
import com.tudou.agent.wiki.service.QueryService;
import com.tudou.agent.wiki.service.RetrieveService;
import com.tudou.agent.wiki.service.SummaryService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/**
 * 问答与检索控制器。
 *
 * <p>对应原 LlamaIndex 系统的 web 路由：RAG 问答、纯检索、按部分检索、全文总结、流式回答、异步查询。</p>
 */
@RestController
@RequestMapping("/api")
public class QueryController {

    private static final Logger log = LoggerFactory.getLogger(QueryController.class);

    private final QueryService queryService;
    private final RetrieveService retrieveService;
    private final SummaryService summaryService;
    private final QualityWikiProperties properties;

    public QueryController(QueryService queryService, RetrieveService retrieveService,
                          SummaryService summaryService, QualityWikiProperties properties) {
        this.queryService = queryService;
        this.retrieveService = retrieveService;
        this.summaryService = summaryService;
        this.properties = properties;
    }

    /**
     * RAG 问答：检索 Wiki + LLM 合成 + 来源追踪。
     */
    @PostMapping("/quickstart")
    public AnswerResponse quickstart(@RequestBody QuestionRequest request) {
        String question = request.normalizedQuestion();
        if (question.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "问题不能为空");
        }
        int topK = request.normalizedTopK(properties.getDefaultTopK(), properties.getMaxTopK());
        log.info("/api/quickstart: question={}, topK={}", preview(question), topK);
        return queryService.ask(question, topK);
    }

    /**
     * 异步查询（与 quickstart 一致，保留兼容旧前端）。
     */
    @PostMapping("/async")
    public AnswerResponse async(@RequestBody QuestionRequest request) {
        return quickstart(request);
    }

    /**
     * 纯向量检索（不调用 LLM），可选按文件名过滤。
     */
    @PostMapping("/retrieve")
    public RetrieveResponse retrieve(@RequestBody RetrieveRequest request) {
        String question = request.normalizedQuestion();
        if (question.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "检索问题不能为空");
        }
        int topK = request.normalizedTopK(properties.getDefaultTopK(), properties.getMaxTopK());
        String fileName = request.normalizedFileName();
        log.info("/api/retrieve: question={}, topK={}, fileName={}", preview(question), topK, fileName);
        return retrieveService.retrieve(question, topK, fileName);
    }

    /**
     * 按规范部分编号检索。
     */
    @PostMapping("/retrieve/part")
    public RetrieveResponse retrieveByPart(@RequestBody RetrieveByPartRequest request) {
        String question = request.normalizedQuestion();
        if (question.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "检索问题不能为空");
        }
        int partNumber = request.normalizedPartNumber();
        int topK = request.normalizedTopK(properties.getDefaultTopK(), properties.getMaxTopK());
        log.info("/api/retrieve/part: question={}, partNumber={}, topK={}", preview(question), partNumber, topK);
        return retrieveService.retrieveByPart(question, partNumber, topK);
    }

    /**
     * 全文总结。
     */
    @PostMapping("/summary")
    public SummaryResponse summary(@RequestBody QuestionRequest request) {
        String question = request.normalizedQuestion();
        if (question.isEmpty()) {
            question = "总结时空数据规范核心内容";
        }
        log.info("/api/summary: question={}", preview(question));
        String answer = summaryService.summarize(question);
        return new SummaryResponse(answer);
    }

    /**
     * SSE 流式问答：逐 token 推送生成结果。
     */
    @PostMapping(value = "/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter stream(@RequestBody QuestionRequest request) {
        String question = request.normalizedQuestion();
        if (question.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "问题不能为空");
        }
        int topK = request.normalizedTopK(properties.getDefaultTopK(), properties.getMaxTopK());
        log.info("/api/stream: question={}, topK={}", preview(question), topK);

        // 超时设为 5 分钟，覆盖长答案生成。
        SseEmitter emitter = new SseEmitter(300_000L);

        // 在独立线程中执行流式生成，避免阻塞请求线程。
        Thread.startVirtualThread(() -> {
            try {
                QueryService.RagContext ctx = queryService.prepareStream(question, topK);
                queryService.streamAnswer(ctx, token -> {
                    try {
                        Map<String, Object> payload = new LinkedHashMap<>();
                        payload.put("token", token);
                        emitter.send(SseEmitter.event().name("token").data(payload, MediaType.APPLICATION_JSON));
                    } catch (IOException ex) {
                        log.warn("SSE 推送 token 失败: {}", ex.getMessage());
                    }
                });
                // 发送来源信息（流式结束后一次性推送）。
                Map<String, Object> sourcesPayload = new LinkedHashMap<>();
                sourcesPayload.put("sources", ctx.sources());
                emitter.send(SseEmitter.event().name("sources").data(sourcesPayload, MediaType.APPLICATION_JSON));
                emitter.send(SseEmitter.event().name("done").data("[DONE]"));
                emitter.complete();
                log.info("流式问答完成: question={}, sources={}", preview(question), ctx.sources().size());
            } catch (Exception ex) {
                log.error("流式问答异常: question={}, error={}", preview(question), ex.getMessage(), ex);
                emitter.completeWithError(ex);
            }
        });
        return emitter;
    }

    private String preview(String text) {
        if (text == null) {
            return "";
        }
        String compact = text.replaceAll("\\s+", " ").trim();
        return compact.length() <= 80 ? compact : compact.substring(0, 80) + "...";
    }
}
