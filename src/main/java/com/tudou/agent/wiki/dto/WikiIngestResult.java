package com.tudou.agent.wiki.dto;

/**
 * Wiki 摄取/重建结果（旧接口兼容用）。
 *
 * <p>新分步摄取接口返回 {@link IngestStepResult}（单步）或 {@link IngestFullResult}（一键），
 * 本 DTO 仅保留用于兼容旧前端的 {@code /api/wiki/ingest} 端点返回结构。</p>
 *
 * @param status 处理状态，常见值为 ok、skipped、failed。
 * @param message 面向前端的简短说明。
 * @param sourceCount 参与摄取的 PDF 数量。
 * @param wikiPageCount 生成的 Wiki Markdown 页面数量。
 * @param skipped 是否因为 source hash 未变化而跳过重新生成。
 * @param logEntry 追加到 log.md 的日志标题，便于排查最近一次操作。
 */
public record WikiIngestResult(
        String status,
        String message,
        int sourceCount,
        int wikiPageCount,
        boolean skipped,
        String logEntry
) {
}
