package com.tudou.agent.wiki.dto;

import java.util.List;

/**
 * 带来源的问答响应。
 *
 * @param answer 模型或抽取式兜底生成的答案。
 * @param sources 支撑答案的 Wiki/PDF 来源列表。
 */
public record AnswerResponse(
        String answer,
        List<SourceRef> sources
) {
}
