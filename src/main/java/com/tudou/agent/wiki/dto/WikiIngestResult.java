package com.tudou.agent.wiki.dto;

import com.fasterxml.jackson.annotation.JsonProperty;

/**
 * Wiki 摄取/重建结果。
 *
 * @param status 处理状态，常见值为 ok、skipped、failed。
 * @param message 面向前端的简短说明。
 * @param sourceCount 参与摄取的 PDF 数量。
 * @param wikiPageCount 生成或读取到的 Wiki Markdown 页面数量。
 * @param indexedDocumentCount 写入向量库的 Document/chunk 数量。
 * @param skipped 是否因为 source hash 未变化而跳过重新生成。
 * @param logEntry 追加到 log.md 的日志标题，便于排查最近一次操作。
 */
public record WikiIngestResult(
        String status,
        String message,
        @JsonProperty("source_count") int sourceCount,
        @JsonProperty("wiki_page_count") int wikiPageCount,
        @JsonProperty("indexed_document_count") int indexedDocumentCount,
        boolean skipped,
        @JsonProperty("log_entry") String logEntry
) {
}
