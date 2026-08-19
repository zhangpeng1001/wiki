package com.tudou.agent.wiki.dto;

import com.fasterxml.jackson.annotation.JsonAlias;

/**
 * 按规范部分编号限定检索范围的请求。
 *
 * @param question 检索问题。
 * @param partNumber 规范部分编号，当前标准资料为第 1 到第 7 部分。
 * @param topK 返回条数。
 */
public record RetrieveByPartRequest(
        String question,
        @JsonAlias("part_number") Integer partNumber,
        @JsonAlias("top_k") Integer topK
) {

    /**
     * 标准化问题文本，空输入由控制器返回 400，避免查询空向量。
     */
    public String normalizedQuestion() {
        return question == null ? "" : question.trim();
    }

    /**
     * 返回合法部分编号；非法值回退到第 1 部分，控制器仍会在日志中记录原始输入。
     */
    public int normalizedPartNumber() {
        int value = partNumber == null ? 1 : partNumber;
        return Math.max(1, Math.min(value, 7));
    }

    /**
     * 计算带边界保护的 topK。
     */
    public int normalizedTopK(int defaultTopK, int maxTopK) {
        int value = topK == null ? defaultTopK : topK;
        return Math.max(1, Math.min(value, maxTopK));
    }
}
