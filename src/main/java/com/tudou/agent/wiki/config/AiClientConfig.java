package com.tudou.agent.wiki.config;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * AI 客户端配置。
 *
 * <p>Spring AI 的 OpenAI starter 会根据 {@code spring.ai.openai.*} 自动创建 {@link ChatModel}。
 * 本配置只把底层模型包装成更适合业务使用的 {@link ChatClient}，让后续服务可以使用 fluent API
 * 构造 system/user prompt、流式输出和结构化输出。</p>
 */
@Configuration
public class AiClientConfig {

    private static final Logger log = LoggerFactory.getLogger(AiClientConfig.class);

    /**
     * 创建业务共用 ChatClient。
     *
     * @param chatModel Spring AI 自动配置的聊天模型。
     * @return ChatClient，供 Wiki 编译、问答、总结和方案编排复用。
     */
    @Bean
    public ChatClient qualityChatClient(ChatModel chatModel) {
        log.info("初始化 ChatClient: chatModelType={}", chatModel.getClass().getName());
        return ChatClient.builder(chatModel).build();
    }
}
