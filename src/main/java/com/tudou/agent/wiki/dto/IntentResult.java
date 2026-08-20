package com.tudou.agent.wiki.dto;

import com.fasterxml.jackson.annotation.JsonProperty;

/**
 * 意图识别结构化结果。
 *
 * <p>由 {@link com.tudou.agent.wiki.service.SchemeIntentService} 通过 LLM 结构化输出获得。
 * 用于在方案生成前判断用户输入是否为真实的质检方案要求，避免对闲聊/无关问题浪费完整方案生成流程。</p>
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
}
