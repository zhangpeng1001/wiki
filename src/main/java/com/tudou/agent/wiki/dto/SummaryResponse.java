package com.tudou.agent.wiki.dto;

/**
 * 全文总结响应。
 *
 * @param answer 基于全部 Wiki 页面归纳出的总结文本。
 */
public record SummaryResponse(String answer) {
}
