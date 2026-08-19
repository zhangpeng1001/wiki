package com.tudou.agent.wiki.service;

import java.util.List;

import com.tudou.agent.wiki.dto.RetrieveResponse;
import com.tudou.agent.wiki.dto.SourceRef;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.document.Document;
import org.springframework.stereotype.Service;

/**
 * 纯检索服务（不调用 LLM）。
 *
 * <p>提供基于向量相似度的检索能力，支持按 Wiki 文件名或规范部分编号过滤，
 * 便于调试检索质量与限定检索范围。对应原 LlamaIndex 系统的
 * {@code metadata_filter.retrieve/retrieve_by_part}。</p>
 */
@Service
public class RetrieveService {

    private static final Logger log = LoggerFactory.getLogger(RetrieveService.class);

    private final WikiIndexService wikiIndexService;
    private final SourceTracker sourceTracker;

    public RetrieveService(WikiIndexService wikiIndexService, SourceTracker sourceTracker) {
        this.wikiIndexService = wikiIndexService;
        this.sourceTracker = sourceTracker;
    }

    /**
     * 纯向量检索，可选按文件名过滤。
     *
     * @param question  检索问题。
     * @param topK      返回条数。
     * @param fileName  可选的 Wiki 文件名过滤；null/空白表示不过滤。
     * @return 检索响应（含来源列表）。
     */
    public RetrieveResponse retrieve(String question, int topK, String fileName) {
        log.info("纯检索: question={}, topK={}, fileName={}", preview(question), topK, fileName);
        List<Document> docs = wikiIndexService.similaritySearch(question, topK, fileName);
        List<SourceRef> refs = sourceTracker.toSourceRefs(docs);
        log.info("检索结果: count={}, filtered={}", refs.size(), fileName != null);
        return new RetrieveResponse(null, refs);
    }

    /**
     * 按规范部分编号检索。
     *
     * @param question   检索问题。
     * @param partNumber 规范部分编号（1~7）。
     * @param topK       返回条数。
     * @return 检索响应（含部分编号）。
     */
    public RetrieveResponse retrieveByPart(String question, int partNumber, int topK) {
        log.info("按部分检索: question={}, partNumber={}, topK={}", preview(question), partNumber, topK);
        List<Document> docs = wikiIndexService.similaritySearchByPart(question, partNumber, topK);
        List<SourceRef> refs = sourceTracker.toSourceRefs(docs);
        log.info("部分检索结果: partNumber={}, count={}", partNumber, refs.size());
        return new RetrieveResponse(partNumber, refs);
    }

    private String preview(String text) {
        if (text == null) {
            return "";
        }
        String compact = text.replaceAll("\\s+", " ").trim();
        return compact.length() <= 100 ? compact : compact.substring(0, 100) + "...";
    }
}
