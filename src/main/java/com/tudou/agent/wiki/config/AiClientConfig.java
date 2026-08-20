package com.tudou.agent.wiki.config;

import java.net.http.HttpClient;
import java.time.Duration;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.web.client.RestClient;

/**
 * AI 客户端配置。
 *
 * <p>Spring AI 的 OpenAI starter 会根据 {@code spring.ai.openai.*} 自动创建 {@link ChatModel}。
 * 本配置把底层模型包装成更适合业务使用的 {@link ChatClient}，让后续服务可以使用 fluent API
 * 构造 system/user prompt、流式输出和结构化输出。</p>
 *
 * <p>同时通过 {@link RestClient.Builder} Bean 为 Spring AI 的 OpenAI HTTP 客户端设置连接和读超时，
 * 避免 LLM 网关响应缓慢时 HTTP 调用长时间阻塞（{@code Future.get} 超时只放弃等待结果，
 * 不会中断底层 HTTP 线程）。Spring AI 自动配置会优先使用容器中已有的 {@code RestClient.Builder}。</p>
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
     * 为 Spring AI 的 OpenAI HTTP 客户端设置连接和读超时。
     *
     * <p>Spring AI 的 RestClient 默认无读超时或超时很长，导致 LLM 网关响应缓慢时
     * HTTP 调用长时间阻塞。此 Bean 使用 {@link JdkClientHttpRequestFactory}（Java 21 HttpClient）
     * 设置超时，Spring AI 自动配置会复用容器中的 {@code RestClient.Builder}。</p>
     *
     * @param connectTimeoutSeconds 连接超时（秒），默认 10。
     * @param readTimeoutSeconds    读超时（秒），默认 50。应小于 {@code quality.wiki.llm-call-timeout-seconds}，
     *                              确保 HTTP 层先超时、应用层重试逻辑能正常工作。
     * @return 预配置超时的 RestClient.Builder。
     */
    @Bean
    public RestClient.Builder restClientBuilder(
            @Value("${quality.wiki.openai-connect-timeout-seconds:10}") int connectTimeoutSeconds,
            @Value("${quality.wiki.openai-read-timeout-seconds:50}") int readTimeoutSeconds) {
        log.info("配置 OpenAI HTTP 客户端超时: connectTimeoutSec={}, readTimeoutSec={}",
                connectTimeoutSeconds, readTimeoutSeconds);
        HttpClient httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(connectTimeoutSeconds))
                .build();
        JdkClientHttpRequestFactory factory = new JdkClientHttpRequestFactory(httpClient);
        factory.setReadTimeout(Duration.ofSeconds(readTimeoutSeconds));
        return RestClient.builder().requestFactory(factory);
    }
}
