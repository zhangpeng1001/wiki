package com.tudou.agent.wiki.config;

import java.nio.file.Path;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 质检 LLM Wiki 的业务配置。
 *
 * <p>纯 LLM Wiki 范式配置：只保留路径、知识库标识、LLM 调用超时/重试参数。
 * 不再包含任何 RAG 相关配置（向量库、嵌入、切块、检索条数等已全部移除）。</p>
 *
 * <p>路径默认使用当前工程根目录下的相对路径，方便开发时直接运行，
 * 也便于部署时通过环境变量覆盖。</p>
 */
@ConfigurationProperties(prefix = "quality.wiki")
public class QualityWikiProperties {

    /**
     * 原始 PDF 规范目录。该目录是事实来源，应用只读取不修改。
     */
    private Path standardDir = Path.of("standard");

    /**
     * LLM Wiki Markdown 输出目录。该目录由应用维护，可通过 rebuild 从 PDF 重新生成。
     */
    private Path wikiDir = Path.of("llm-wiki");

    /**
     * 轻量运行时元信息目录：source hash manifest 与 PDF 解析缓存（parsed-cache/）。
     */
    private Path storageDir = Path.of("storage");

    /**
     * 知识库标识，写入 manifest 用于复用判断。
     */
    private String knowledgeBaseId = "quality_llm_wiki";

    /**
     * 是否在应用启动后自动摄取。生产环境通常保持 false，避免每次发布都触发 LLM 编译。
     */
    private boolean autoIngestOnStartup = false;

    /**
     * LLM 单次调用超时时间（秒）。超时后会触发重试，重试耗尽直接抛异常（不降级）。
     */
    private int llmCallTimeoutSeconds = 60 * 10;

    /**
     * LLM 调用失败后的最大重试次数。0 表示不重试，直接抛异常。
     */
    private int llmMaxRetries = 1;

    /**
     * LLM 重试间隔基础值（毫秒）。采用指数退避：第 N 次重试等待 retryBackoffMs * 2^(N-1)。
     */
    private int llmRetryBackoffMs = 3000;

    /**
     * 单份 PDF 喂给 LLM 的最大字符数（每块）。超过该值会按页切分后分别编译，再由 LLM 合并。
     */
    private int llmChunkSize = 120000;

    /**
     * 是否并行编译来源页（基于 Java 21 虚拟线程）。显著提升多 PDF 场景的总体吞吐。
     */
    private boolean parallelSourcePageEnabled = true;

    public Path getStandardDir() {
        return standardDir;
    }

    public void setStandardDir(Path standardDir) {
        this.standardDir = standardDir;
    }

    public Path getWikiDir() {
        return wikiDir;
    }

    public void setWikiDir(Path wikiDir) {
        this.wikiDir = wikiDir;
    }

    public Path getStorageDir() {
        return storageDir;
    }

    public void setStorageDir(Path storageDir) {
        this.storageDir = storageDir;
    }

    public String getKnowledgeBaseId() {
        return knowledgeBaseId;
    }

    public void setKnowledgeBaseId(String knowledgeBaseId) {
        this.knowledgeBaseId = knowledgeBaseId;
    }

    public boolean isAutoIngestOnStartup() {
        return autoIngestOnStartup;
    }

    public void setAutoIngestOnStartup(boolean autoIngestOnStartup) {
        this.autoIngestOnStartup = autoIngestOnStartup;
    }

    public int getLlmCallTimeoutSeconds() {
        return llmCallTimeoutSeconds;
    }

    public void setLlmCallTimeoutSeconds(int llmCallTimeoutSeconds) {
        this.llmCallTimeoutSeconds = llmCallTimeoutSeconds;
    }

    public int getLlmMaxRetries() {
        return llmMaxRetries;
    }

    public void setLlmMaxRetries(int llmMaxRetries) {
        this.llmMaxRetries = llmMaxRetries;
    }

    public int getLlmRetryBackoffMs() {
        return llmRetryBackoffMs;
    }

    public void setLlmRetryBackoffMs(int llmRetryBackoffMs) {
        this.llmRetryBackoffMs = llmRetryBackoffMs;
    }

    public int getLlmChunkSize() {
        return llmChunkSize;
    }

    public void setLlmChunkSize(int llmChunkSize) {
        this.llmChunkSize = llmChunkSize;
    }

    public boolean isParallelSourcePageEnabled() {
        return parallelSourcePageEnabled;
    }

    public void setParallelSourcePageEnabled(boolean parallelSourcePageEnabled) {
        this.parallelSourcePageEnabled = parallelSourcePageEnabled;
    }
}
