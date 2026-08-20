package com.tudou.agent.wiki.config;

import java.time.Duration;

import com.openai.core.Timeout;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.openai.http.okhttp.OpenAiHttpClientBuilderCustomizer;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * AI 客户端配置。
 *
 * <p>Spring AI 的 OpenAI starter 会根据 {@code spring.ai.openai.*} 自动创建 {@link ChatModel}。
 * 本配置把底层模型包装成更适合业务使用的 {@link ChatClient}，让后续服务可以使用 fluent API
 * 构造 system/user prompt、流式输出和结构化输出。</p>
 *
 * <p>同时通过 {@link OpenAiHttpClientBuilderCustomizer} 定制 Spring AI 2.0 实际使用的
 * {@code SpringAiOpenAiHttpClient}（底层为 OkHttp + openai-java SDK）超时参数。
 * 这样可以避免出现“业务层已放宽超时，但 SDK 仍按默认 60 秒请求超时 + 默认重试”导致的误判。</p>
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

    /**
     * 为 Spring AI 2.0 的 OpenAI HTTP 客户端设置连接/读/写/整请求超时。
     *
     * <p>重要背景：当前项目使用的是 Spring AI 2.0 的 OpenAI Starter，实际发请求的是
     * {@code SpringAiOpenAiHttpClient -> okhttp3.OkHttpClient}，而不是 {@code RestClient}。
     * 因此这里必须走 {@link OpenAiHttpClientBuilderCustomizer} 才能让超时真正作用到线上请求链路。</p>
     *
     * @param connectTimeoutSeconds 连接超时（秒），默认 10。
     * @param readTimeoutSeconds    读超时（秒），同时也作为写超时与整请求超时，默认 50。
     *                              之所以统一设置，是因为 openai-java SDK 的 Timeout 会分别映射到
     *                              connect/read/write/request 四类超时，若只设 request，其他项仍可能落回默认值。
     * @return 可被 Spring AI OpenAI 自动配置识别的 HTTP 客户端定制器。
     */
    @Bean
    public OpenAiHttpClientBuilderCustomizer openAiHttpClientBuilderCustomizer(
            @Value("${quality.wiki.openai-connect-timeout-seconds:10}") int connectTimeoutSeconds,
            @Value("${quality.wiki.openai-read-timeout-seconds:50}") int readTimeoutSeconds) {
        Duration connectTimeout = Duration.ofSeconds(connectTimeoutSeconds);
        Duration ioTimeout = Duration.ofSeconds(readTimeoutSeconds);

        log.info("配置 OpenAI SDK HTTP 客户端超时: connectTimeoutSec={}, ioTimeoutSec={}",
                connectTimeoutSeconds, readTimeoutSeconds);

        return builder -> builder.timeout(Timeout.builder()
                .connect(connectTimeout)
                .read(ioTimeout)
                .write(ioTimeout)
                .request(ioTimeout)
                .build());
    }
}
