package com.tudou.agent.wiki;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;

/**
 * 质检规范 LLM Wiki 应用启动类。
 *
 * <p>本服务采用 Spring Boot 承载 HTTP API 与静态前端，采用 Spring AI 连接
 * OpenAI-compatible 模型与 Milvus 向量库。业务上不再直接把 PDF 切块后作为唯一知识源，
 * 而是先把 PDF 编译为可读、可维护、可版本化的 Markdown Wiki 页面，再对 Wiki 页面进行检索、
 * 问答、总结和质检方案编排。</p>
 */
@SpringBootApplication
@ConfigurationPropertiesScan
public class QualityWikiApplication {

    /**
     * Spring Boot 标准入口。
     *
     * @param args 命令行参数，Spring Boot 会自动解析其中的 profile、端口等配置覆盖项。
     */
    public static void main(String[] args) {
        SpringApplication.run(QualityWikiApplication.class, args);
    }
}
