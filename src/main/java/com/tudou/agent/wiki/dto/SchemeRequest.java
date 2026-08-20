package com.tudou.agent.wiki.dto;

/**
 * 自然语言生成质检方案的请求。
 *
 * <p>纯 LLM Wiki 范式下，方案编排上下文获取改为 LLM 导航式（调用 WikiQueryService），
 * 不再需要 context_top_k 检索条数参数，因此删除了 {@code contextTopK} 字段。</p>
 *
 * @param requirement 用户描述的质检需求，例如"检测点编号唯一、必填字段完整"。
 */
public record SchemeRequest(String requirement) {

    /**
     * 标准化需求文本，空需求会由控制器返回 400。
     */
    public String normalizedRequirement() {
        return requirement == null ? "" : requirement.trim();
    }
}
