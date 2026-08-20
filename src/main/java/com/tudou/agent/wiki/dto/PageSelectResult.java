package com.tudou.agent.wiki.dto;

import java.util.List;

import com.fasterxml.jackson.annotation.JsonProperty;

/**
 * LLM 导航式问答 - 第一次 LLM 调用的结构化输出：页面选择。
 *
 * <p>LLM 根据用户问题 + 全部 Wiki 页面标题/摘要列表，返回最相关的 pageId 列表。
 * 后续读取这些页面的完整正文喂给第二次 LLM 调用生成答案。</p>
 *
 * @param selectedPageIds LLM 选中的相关页面 ID 列表（相对路径去扩展名）。
 * @param reason 选择理由，用于日志与调试。
 */
public record PageSelectResult(
        @JsonProperty("selected_page_ids") List<String> selectedPageIds,
        String reason
) {
}
