package com.tudou.agent.wiki.dto;

import com.fasterxml.jackson.annotation.JsonAlias;

/**
 * 通用问答请求。
 *
 * @param question 用户输入的问题或总结指令。
 * @param topK 检索条数，兼容前端/旧系统传入的 snake_case 字段 {@code top_k}。
 */
public record QuestionRequest(
        String question,
        @JsonAlias("top_k") Integer topK
) {

    /**
     * 返回去除首尾空白后的问题文本。
     *
     * <p>控制器会用该方法判断空输入，避免空字符串继续触发向量检索和 LLM 调用。</p>
     */
    public String normalizedQuestion() {
        return question == null ? "" : question.trim();
    }

    /**
     * 计算带边界保护的 topK。
     *
     * @param defaultTopK 配置中的默认值。
     * @param maxTopK 配置中允许的最大值。
     * @return 落在 [1, maxTopK] 之间的检索条数。
     */
    public int normalizedTopK(int defaultTopK, int maxTopK) {
        int value = topK == null ? defaultTopK : topK;
        return Math.max(1, Math.min(value, maxTopK));
    }
}
