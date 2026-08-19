package com.tudou.agent.wiki.dto;

import com.fasterxml.jackson.annotation.JsonProperty;

/**
 * 意图识别结构化结果。
 *
 * <p>由 SchemeIntentService 通过 ChatClient 结构化输出获得。用于在方案生成前判断
 * 用户输入是否为真实的质检方案要求，避免对闲聊/无关问题浪费完整 RAG 流程。</p>
 *
 * @param isQualityRequirement 是否为质检方案要求。True 放行进入方案生成；False 返回引导提示。
 * @param reason 判定理由，简短说明依据，用于日志与调试。
 * @param suggestion 判定为 False 时给用户的引导提示；为 True 时可为空字符串。
 */
public record IntentResult(
        @JsonProperty("is_quality_requirement") boolean isQualityRequirement,
        String reason,
        String suggestion
) {

    /**
     * 异常兜底默认放行结果，保证主流程可用性优先。
     *
     * @param reason 放行原因（通常是异常信息）。
     * @return isQualityRequirement=true 的默认结果。
     */
    public static IntentResult passByDefault(String reason) {
        return new IntentResult(true, reason, "");
    }
}
