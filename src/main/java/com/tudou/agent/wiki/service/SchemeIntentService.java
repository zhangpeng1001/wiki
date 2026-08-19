package com.tudou.agent.wiki.service;

import com.tudou.agent.wiki.dto.IntentResult;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.stereotype.Service;
import org.springframework.util.StopWatch;

/**
 * 质检方案意图识别服务。
 *
 * <p>在方案生成主流程之前，对用户输入做一次轻量 LLM 意图识别，判断其是否为「真实的质检方案要求」。
 * 以预定义检查项清单（{@link CheckItemCatalog}）作为系统能识别的质检能力域参照，
 * 避免对闲聊/无关问题浪费完整 RAG 流程。</p>
 *
 * <p>对应原 LlamaIndex 系统的 {@code scheme_intent.recognize_scheme_intent}。</p>
 *
 * <p>异常兜底：意图识别自身 LLM 调用失败时默认放行（isQualityRequirement=true），
 * 保证主流程可用性优先。</p>
 */
@Service
public class SchemeIntentService {

    private static final Logger log = LoggerFactory.getLogger(SchemeIntentService.class);

    private final ChatClient chatClient;
    private final CheckItemCatalog checkItemCatalog;

    public SchemeIntentService(ChatClient chatClient, CheckItemCatalog checkItemCatalog) {
        this.chatClient = chatClient;
        this.checkItemCatalog = checkItemCatalog;
    }

    /**
     * 对用户输入做意图识别。
     *
     * @param requirement 用户的自然语言输入。
     * @return IntentResult，含 isQualityRequirement/reason/suggestion。
     */
    public IntentResult recognize(String requirement) {
        log.info("意图识别开始: requirement={}", preview(requirement));
        StopWatch stopWatch = new StopWatch("scheme-intent");
        stopWatch.start();

        String checkItemsText = checkItemCatalog.formatForPrompt();
        String prompt = buildIntentPrompt(requirement, checkItemsText);

        try {
            // 使用 Spring AI 结构化输出，把 LLM 返回直接映射为 IntentResult。
            IntentResult result = chatClient.prompt()
                    .user(prompt)
                    .call()
                    .entity(IntentResult.class);
            stopWatch.stop();
            log.info("意图识别完成: isQualityRequirement={}, reason={}, elapsedMs={}",
                    result.isQualityRequirement(), result.reason(), stopWatch.getTotalTimeMillis());
            return result;
        } catch (Exception ex) {
            // 异常兜底：默认放行，避免意图识别故障阻断方案生成主流程。
            stopWatch.stop();
            log.warn("意图识别 LLM 调用异常，默认放行: error={}, elapsedMs={}",
                    ex.getMessage(), stopWatch.getTotalTimeMillis());
            return IntentResult.passByDefault("意图识别异常，默认放行: " + ex.getMessage());
        }
    }

    /**
     * 构建意图识别 prompt。
     */
    private String buildIntentPrompt(String requirement, String checkItemsText) {
        return """
                你是实景三维质检方案的意图识别专家。请判断「用户输入」是否为真实的质检方案要求。

                ## 系统能识别的质检能力域（预定义检查项清单）
                以下检查项覆盖了系统支持的质检能力域（字段检查、几何检查、坐标系检查、图层一致性、值域、时间有效性、编码匹配等）：
                %s

                ## 用户输入
                %s

                ## 判定规则
                1. 若「用户输入」描述了可映射到上述任一检查项能力域的质检要求，即使未出现"质检方案"关键字
                   （例如"检测点坐标精度不超过0.5米，编号唯一"、"检查图层是否使用平面坐标系"、"字段值是否唯一"），
                   则 is_quality_requirement=true。
                2. 若「用户输入」为闲聊、问候、与质检无关的问题（例如"你好"、"今天天气怎么样"、"帮我写首诗"），
                   则 is_quality_requirement=false，并在 suggestion 中给出质检需求示例引导用户重新输入。
                3. suggestion 示例："请输入具体的质检需求，例如：检测点坐标精度不超过0.5米，编号唯一；或：检查图层字段是否完整、是否使用平面坐标系。"

                请输出结构化结果，包含字段：is_quality_requirement(boolean)、reason(string)、suggestion(string)。
                """.formatted(checkItemsText, requirement);
    }

    private String preview(String text) {
        if (text == null) {
            return "";
        }
        String compact = text.replaceAll("\\s+", " ").trim();
        return compact.length() <= 100 ? compact : compact.substring(0, 100) + "...";
    }
}
