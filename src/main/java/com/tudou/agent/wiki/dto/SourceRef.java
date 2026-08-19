package com.tudou.agent.wiki.dto;

import com.fasterxml.jackson.annotation.JsonProperty;

/**
 * 问答、检索、方案编排中的来源引用。
 *
 * <p>旧系统只展示向量 chunk 的文件名和分数；LLM Wiki 版把来源升级为“Wiki 页面 + 原 PDF + 页码/部分”。
 * 这样用户既能看到模型参考了哪篇知识页，也能回到原始 PDF 事实来源核验。</p>
 *
 * @param position 来源排序，从 1 开始。
 * @param pageId Wiki 页面稳定 ID。
 * @param title Wiki 页面标题。
 * @param fileName 原 PDF 文件名或由 PDF 提取出的来源文件名。
 * @param filePath Wiki 页面路径，前端用于展示，不直接开放文件读写能力。
 * @param partNumber 规范部分编号。
 * @param pageNumber 原 PDF 页码；跨页或未知时可为空。
 * @param score 相似度分数，由 VectorStore 返回；部分向量库可能为空。
 * @param preview 来源内容预览，已截断，避免响应过大。
 */
public record SourceRef(
        int position,
        @JsonProperty("page_id") String pageId,
        String title,
        @JsonProperty("file_name") String fileName,
        @JsonProperty("file_path") String filePath,
        @JsonProperty("part_number") Integer partNumber,
        @JsonProperty("page_number") Integer pageNumber,
        Double score,
        String preview
) {
}
