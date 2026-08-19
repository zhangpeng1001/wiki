package com.tudou.agent.wiki.dto;

import com.fasterxml.jackson.annotation.JsonAlias;

/**
 * 纯检索请求。
 *
 * @param question 检索问题。
 * @param topK 返回的相似内容条数。
 * @param fileName 可选来源文件过滤条件，兼容旧系统的 {@code file_name} 入参。
 */
public record RetrieveRequest(
        String question,
        @JsonAlias("top_k") Integer topK,
        @JsonAlias("file_name") String fileName
) {

    /**
     * 标准化问题文本，便于控制器做空值校验。
     */
    public String normalizedQuestion() {
        return question == null ? "" : question.trim();
    }

    /**
     * 标准化文件名过滤条件，空白字符串视为未指定。
     */
    public String normalizedFileName() {
        if (fileName == null || fileName.isBlank()) {
            return null;
        }
        return fileName.trim();
    }

    /**
     * 计算带边界保护的 topK，防止前端误传过大值造成检索和 prompt 膨胀。
     */
    public int normalizedTopK(int defaultTopK, int maxTopK) {
        int value = topK == null ? defaultTopK : topK;
        return Math.max(1, Math.min(value, maxTopK));
    }
}
