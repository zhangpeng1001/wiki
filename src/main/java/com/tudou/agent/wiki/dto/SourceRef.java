package com.tudou.agent.wiki.dto;

/**
 * 问答、方案编排中的来源引用。
 *
 * <p>纯 LLM Wiki 范式下，来源 = LLM 导航式选中的 Wiki 页。不再有向量相似度分数，
 * 因此删除了 {@code score} 字段。来源追踪由 {@code WikiQueryService} 在选页阶段完成。</p>
 *
 * <p>字段以 camelCase 序列化，与前端 {@code app.js} 中 {@code renderSources} 的
 * {@code s.pageId}、{@code s.fileName}、{@code s.partNumber} 等访问保持一致。</p>
 *
 * @param position 来源排序，从 1 开始。
 * @param pageId Wiki 页面稳定 ID（相对路径去扩展名）。
 * @param title Wiki 页面标题。
 * @param fileName 原 PDF 文件名（来源页有，主题页可为 null）。
 * @param filePath Wiki 页面相对路径，前端用于展示。
 * @param partNumber 规范部分编号；跨文档页面可为 null。
 * @param pageNumber 原 PDF 页码；当前实现不细分页码，统一为 null。
 * @param preview 来源内容预览，已截断，避免响应过大。
 */
public record SourceRef(
        int position,
        String pageId,
        String title,
        String fileName,
        String filePath,
        Integer partNumber,
        Integer pageNumber,
        String preview
) {
}
