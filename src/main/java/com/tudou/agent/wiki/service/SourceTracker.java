package com.tudou.agent.wiki.service;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import com.tudou.agent.wiki.dto.SourceRef;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.document.Document;
import org.springframework.stereotype.Service;

/**
 * 来源追踪服务。
 *
 * <p>把向量检索命中的 Document（Wiki chunk，含 metadata）转为 {@link SourceRef}，
 * 实现双重溯源：既展示 LLM 参考的 Wiki 页面（pageId/title），也回溯到原始 PDF 事实来源
 * （fileName/partNumber/pageNumber）。</p>
 *
 * <p>对应原 LlamaIndex 系统的 {@code source_tracker.format_sources/sources_to_dict}。</p>
 */
@Service
public class SourceTracker {

    private static final Logger log = LoggerFactory.getLogger(SourceTracker.class);

    /**
     * 把检索结果转为来源引用列表。
     *
     * @param documents 向量检索命中的 Document 列表（含 score metadata）。
     * @return 按 position 排序的 SourceRef 列表；无结果时返回空列表。
     */
    public List<SourceRef> toSourceRefs(List<Document> documents) {
        if (documents == null || documents.isEmpty()) {
            log.info("来源追踪: 无来源节点");
            return List.of();
        }
        List<SourceRef> refs = new ArrayList<>();
        int missingScore = 0;
        for (int i = 0; i < documents.size(); i++) {
            Document doc = documents.get(i);
            Map<String, Object> meta = doc.getMetadata();
            Double score = extractScore(meta);
            if (score == null) {
                missingScore++;
            }
            String pageId = str(meta, "wiki_page_id");
            String title = str(meta, "title");
            String fileName = str(meta, "file_name");
            String filePath = str(meta, "file_path");
            Integer partNumber = intVal(meta, "part_number");
            Integer pageNumber = intVal(meta, "page_number");
            String preview = preview(doc.getText(), 200);

            refs.add(new SourceRef(i + 1, pageId, title, fileName, filePath,
                    partNumber, pageNumber, score, preview));
            log.debug("来源 #{}: pageId={}, file={}, part={}, score={}",
                    i + 1, pageId, fileName, partNumber, score);
        }
        if (missingScore > 0) {
            log.warn("有 {} 个来源缺少 score，排序展示可能异常", missingScore);
        }
        log.info("来源追踪完成: count={}, missingScore={}", refs.size(), missingScore);
        return refs;
    }

    /**
     * 从 metadata 提取相似度分数。
     *
     * <p>不同向量库实现方式不同：Milvus 通常存 distance/score，这里兼容多种 key。</p>
     */
    private Double extractScore(Map<String, Object> metadata) {
        for (String key : List.of("score", "distance", "similarity")) {
            Object value = metadata.get(key);
            if (value instanceof Number num) {
                return Math.round(num.doubleValue() * 10000) / 10000.0;
            }
        }
        return null;
    }

    private String str(Map<String, Object> meta, String key) {
        Object value = meta.get(key);
        return value == null ? null : String.valueOf(value);
    }

    private Integer intVal(Map<String, Object> meta, String key) {
        Object value = meta.get(key);
        if (value instanceof Number num) {
            return num.intValue();
        }
        if (value instanceof String text && !text.isBlank()) {
            try {
                return Integer.parseInt(text.trim());
            } catch (NumberFormatException ignored) {
                return null;
            }
        }
        return null;
    }

    /**
     * 压缩为单行预览。
     */
    private String preview(String text, int maxLength) {
        if (text == null) {
            return "";
        }
        String compact = text.replaceAll("\\s+", " ").trim();
        return compact.length() <= maxLength ? compact : compact.substring(0, maxLength) + "...";
    }
}
