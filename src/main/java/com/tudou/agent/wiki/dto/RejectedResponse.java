package com.tudou.agent.wiki.dto;

import com.fasterxml.jackson.annotation.JsonProperty;

/**
 * 方案编排被拒绝响应。
 *
 * <p>当意图识别判定用户输入不是质检方案要求时，方案接口返回该对象（HTTP 200），
 * 前端据此展示引导提示而非走错误分支。</p>
 *
 * @param status 固定为 "rejected"。
 * @param message 面向用户的简短说明。
 * @param suggestion 引导用户重新输入的示例提示。
 */
public record RejectedResponse(
        String status,
        String message,
        @JsonProperty("suggestion") String suggestion
) {
}
