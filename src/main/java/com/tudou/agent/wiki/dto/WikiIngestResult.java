package com.tudou.agent.wiki.dto;

/**
 * Wiki 摄取/重建结果。
 *
 * <p>字段以 camelCase 序列化，与前端 {@code app.js} 中 {@code result.sourceCount} 等访问保持一致。</p>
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
        int sourceCount,
        int wikiPageCount,
        int indexedDocumentCount,
        boolean skipped,
        String logEntry
) {
}
