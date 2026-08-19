package com.tudou.agent.wiki.config;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;

/**
 * Jackson {@link ObjectMapper} 显式配置。
 *
 * <p>背景：Spring Boot 4.1 下 {@code JacksonAutoConfiguration} 在某些场景不会按预期注册
 * {@link ObjectMapper} bean（例如缺少 {@code spring-boot-starter-json} 直传依赖、
 * 自动配置被裁剪、或与 Spring AI 自身的 Jackson 模块产生冲突），导致业务 Service
 * 在构造函数注入 {@link ObjectMapper} 时报：
 * <pre>
 *   Parameter 1 of constructor in WikiManifestService required a bean of type
 *   'com.fasterxml.jackson.databind.ObjectMapper' that could not be found.
 * </pre>
 * 本配置类显式提供一个标准 {@link ObjectMapper} bean，避免依赖自动配置，
 * 保证 manifest 读写等场景具备可用的 JSON 序列化/反序列化能力。</p>
 *
 * <p>注意：这里只做最小必要的特性配置，不强制单引号、不强制 Date 等业务格式，
 * 让默认行为可预测，便于后续业务 DTO 调试。</p>
 */
@Configuration
public class JacksonConfig {

    private static final Logger log = LoggerFactory.getLogger(JacksonConfig.class);

    /**
     * 提供应用级 {@link ObjectMapper} bean。
     *
     * <p>配置说明：
     * <ul>
     *   <li>{@code FAIL_ON_UNKNOWN_PROPERTIES=false}：manifest/DTO 字段演进时容忍未知字段，
     *       避免新增字段导致旧客户端反序列化直接失败。</li>
     *   <li>{@code INDENT_OUTPUT=true}：写出的 JSON 带缩进，便于人工查看 manifest 等持久化文件。</li>
     * </ul>
     * 标记 {@link Primary} 以便在存在多个候选时优先选用本 bean。</p>
     *
     * @return 配置好的 {@link ObjectMapper} 实例。
     */
    @Bean
    @Primary
    public ObjectMapper objectMapper() {
        ObjectMapper mapper = new ObjectMapper()
                .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)
                .enable(SerializationFeature.INDENT_OUTPUT);
        log.info("初始化应用级 ObjectMapper: failOnUnknownProperties=false, indentOutput=true");
        return mapper;
    }
}
