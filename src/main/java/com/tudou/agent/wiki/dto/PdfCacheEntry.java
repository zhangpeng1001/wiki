package com.tudou.agent.wiki.dto;

import java.util.List;

import com.fasterxml.jackson.annotation.JsonProperty;

/**
 * PDF 解析磁盘缓存条目。
 *
 * <p>序列化为 storage/parsed-cache/&lt;sha256&gt;.json。下次解析同 SHA-256 的 PDF 时直接读取缓存，
 * 跳过 PDF 解析过程（需求 4：PDF 文件解析过程中，必须保证之前已经完成解析的内容是可以复用的）。</p>
 *
 * @param partNumber 规范部分编号。
 * @param partName 部分名称。
 * @param fileName 原始 PDF 文件名。
 * @param sha256 文件 SHA-256（同时是缓存文件名）。
 * @param pages 页级文本列表。
 */
public record PdfCacheEntry(
        @JsonProperty("part_number") int partNumber,
        @JsonProperty("part_name") String partName,
        @JsonProperty("file_name") String fileName,
        @JsonProperty("sha256") String sha256,
        List<CachedPage> pages
) {

    /**
     * 缓存的单页文本。
     *
     * @param pageNumber 原始 PDF 页码。
     * @param text 清洗后的页文本。
     */
    public record CachedPage(
            @JsonProperty("page_number") int pageNumber,
            @JsonProperty("text") String text
    ) {
    }
}
