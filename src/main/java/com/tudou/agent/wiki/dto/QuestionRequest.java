package com.tudou.agent.wiki.dto;

/**
 * 通用问答请求。
 *
 * <p>纯 LLM Wiki 范式下，问答改为 LLM 导航式（选页→读页→答），不再需要 top_k 检索条数参数，
 * 因此删除了 {@code topK} 字段。</p>
 *
 * @param question 用户输入的问题或总结指令。
 */
public record QuestionRequest(String question) {

    /**
     * 返回去除首尾空白后的问题文本。
     *
     * <p>控制器会用该方法判断空输入，避免空字符串继续触发 LLM 调用。</p>
     */
    public String normalizedQuestion() {
        return question == null ? "" : question.trim();
    }
}
