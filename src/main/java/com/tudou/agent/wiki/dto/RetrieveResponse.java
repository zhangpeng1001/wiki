package com.tudou.agent.wiki.dto;

import java.util.List;

/**
 * 纯检索响应。
 *
 * <p>字段以 camelCase 序列化，与前端及其他 DTO 保持一致。</p>
 *
 * @param partNumber 按部分检索时返回部分编号；普通检索为空。
 * @param sources 相似 Wiki chunk 来源列表。
 */
public record RetrieveResponse(
        Integer partNumber,
        List<SourceRef> sources
) {
}
