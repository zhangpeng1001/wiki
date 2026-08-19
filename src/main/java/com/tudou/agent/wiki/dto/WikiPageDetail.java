package com.tudou.agent.wiki.dto;

import com.fasterxml.jackson.annotation.JsonProperty;

/**
 * Wiki 页面详情响应。
 *
 * @param info 页面列表信息。
 * @param content Markdown 完整内容。
 */
public record WikiPageDetail(
        WikiPageInfo info,
        @JsonProperty("content") String content
) {
}
