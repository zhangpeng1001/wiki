package com.tudou.agent.wiki.controller;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Map;

import com.tudou.agent.wiki.dto.AnswerResponse;
import com.tudou.agent.wiki.dto.QuestionRequest;
import com.tudou.agent.wiki.dto.SummaryResponse;
import com.tudou.agent.wiki.service.SummaryService;
import com.tudou.agent.wiki.service.WikiQueryService;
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
 * 问答与总结控制器。
 *
 * <p>纯 LLM Wiki 范式：问答改为 LLM 导航式（选页→读页→答），不再有向量检索。
 * 删除了 {@code /retrieve}、{@code /retrieve/part} 与 {@code /async} 端点。</p>
 */
@RestController
@RequestMapping("/api")
public class QueryController {

    private static final Logger log = LoggerFactory.getLogger(QueryController.class);

    private final WikiQueryService wikiQueryService;
    private final SummaryService summaryService;

    public QueryController(WikiQueryService wikiQueryService, SummaryService summaryService) {
        this.wikiQueryService = wikiQueryService;
        this.summaryService = summaryService;
    }

    /**
     * LLM 导航式问答：LLM 选页 → 读页 → 答题。
     */
    @PostMapping("/quickstart")
    public AnswerResponse quickstart(@RequestBody QuestionRequest request) {
        String question = request.normalizedQuestion();
        if (question.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "问题不能为空");
        }
        log.info("/api/quickstart: question={}", preview(question));
        return wikiQueryService.ask(question);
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
        log.info("/api/stream: question={}", preview(question));

        // 超时设为 5 分钟，覆盖长答案生成。
        SseEmitter emitter = new SseEmitter(300_000L);

        // 在独立虚拟线程中执行流式生成，避免阻塞请求线程。
        Thread.startVirtualThread(() -> {
            try {
                WikiQueryService.StreamContext ctx = wikiQueryService.prepareStream(question);
                wikiQueryService.streamAnswer(ctx, token -> {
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
                log.info("流式问答完成: question={}, sources={}",
                        preview(question),
                        ctx.sources() == null ? 0 : ctx.sources().size());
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
