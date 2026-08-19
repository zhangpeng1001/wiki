package com.tudou.agent.wiki.dto;

import com.fasterxml.jackson.annotation.JsonAlias;

/**
 * 自然语言生成质检方案的请求。
 *
 * @param requirement 用户描述的质检需求，例如“检测点编号唯一、必填字段完整”。
 * @param contextTopK 方案编排前检索的 Wiki 上下文条数，兼容旧系统字段 {@code context_top_k}。
 */
public record SchemeRequest(
        String requirement,
        @JsonAlias("context_top_k") Integer contextTopK
) {

    /**
     * 标准化需求文本，空需求会由控制器返回 400。
     */
    public String normalizedRequirement() {
        return requirement == null ? "" : requirement.trim();
    }

    /**
     * 计算方案编排上下文条数，避免一次塞入过多检索结果影响结构化输出稳定性。
     */
    public int normalizedContextTopK(int defaultTopK, int maxTopK) {
        int value = contextTopK == null ? Math.max(defaultTopK, 5) : contextTopK;
        return Math.max(1, Math.min(value, maxTopK));
    }
}
