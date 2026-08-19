package com.tudou.agent.wiki.domain;

import java.time.Instant;
import java.util.List;

import com.fasterxml.jackson.annotation.JsonProperty;

/**
 * LLM Wiki 构建清单。
 *
 * <p>该文件写入 {@code storage/wiki-manifest.json}。它不是知识内容本身，而是用于幂等判断和调试：
 * 哪些 PDF 被处理、哈希是多少、生成了多少 Wiki 页、写入了多少向量 chunk。</p>
 *
 * @param schemaVersion 清单结构版本，后续字段变化时用于兼容处理。
 * @param knowledgeBaseId 知识库标识。
 * @param generatedAt 生成时间。
 * @param sources 原始 PDF 来源列表。
 * @param wikiPageCount Wiki 页面数量。
 * @param indexedDocumentCount 写入向量库的 Document/chunk 数。
 */
public record WikiManifest(
        @JsonProperty("schema_version") int schemaVersion,
        @JsonProperty("knowledge_base_id") String knowledgeBaseId,
        @JsonProperty("generated_at") Instant generatedAt,
        List<SourceEntry> sources,
        @JsonProperty("wiki_page_count") int wikiPageCount,
        @JsonProperty("indexed_document_count") int indexedDocumentCount
) {

    /**
     * 单份原始 PDF 的清单项。
     *
     * @param fileName PDF 文件名。
     * @param partNumber 规范部分编号。
     * @param sha256 文件 SHA-256。
     * @param pageCount 抽取到的非空页数。
     */
    public record SourceEntry(
            @JsonProperty("file_name") String fileName,
            @JsonProperty("part_number") int partNumber,
            String sha256,
            @JsonProperty("page_count") int pageCount
    ) {
    }
}
