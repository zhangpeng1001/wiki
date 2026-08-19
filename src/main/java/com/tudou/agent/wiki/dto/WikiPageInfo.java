package com.tudou.agent.wiki.dto;

import java.time.Instant;

import com.fasterxml.jackson.annotation.JsonProperty;

/**
 * Wiki 页面列表展示对象。
 *
 * @param id 页面稳定 ID，通常来自相对路径去扩展名后的 slug。
 * @param title Markdown 一级标题或文件名兜底。
 * @param category 页面分类，例如 sources、topics、entities、quality-rules。
 * @param path 页面相对路径，供前端浏览和排查。
 * @param summary 页面摘要，来自 YAML/frontmatter 或正文首段抽取。
 * @param sourceCount 页面引用的原始来源数量。
 * @param partNumber 关联的规范部分编号。
 * @param lastModified 文件最后修改时间，便于前端判断是否刚刚重建。
 */
public record WikiPageInfo(
        String id,
        String title,
        String category,
        String path,
        String summary,
        @JsonProperty("source_count") int sourceCount,
        @JsonProperty("part_number") Integer partNumber,
        @JsonProperty("last_modified") Instant lastModified
) {
}
