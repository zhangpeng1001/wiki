package com.tudou.agent.wiki.dto;

import java.util.List;

import com.fasterxml.jackson.annotation.JsonProperty;

/**
 * 纯检索响应。
 *
 * @param partNumber 按部分检索时返回部分编号；普通检索为空。
 * @param sources 相似 Wiki chunk 来源列表。
 */
public record RetrieveResponse(
        @JsonProperty("part_number") Integer partNumber,
        List<SourceRef> sources
) {
}
