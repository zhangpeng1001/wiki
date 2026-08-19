package com.tudou.agent.wiki.config;

import java.nio.file.Path;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 质检 LLM Wiki 的业务配置。
 *
 * <p>Spring AI 自身的模型、Milvus 连接参数交给 {@code spring.ai.*} 自动配置管理；本类只保存
 * 业务层关心的路径、知识库标识、切块参数和运行开关。路径默认使用当前工程根目录下的相对路径，
 * 方便开发时直接在 {@code E:\project\agent\wiki} 运行，也便于部署时通过环境变量覆盖。</p>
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
     * 轻量运行时元信息目录，例如 source hash manifest 与已写入向量文档 ID 清单。
     */
    private Path storageDir = Path.of("storage");

    /**
     * 写入 Milvus metadata 的知识库标识。删除、过滤、健康检查都以该标识限定范围，避免误影响其他 collection 数据。
     */
    private String knowledgeBaseId = "quality_llm_wiki";

    /**
     * 是否在应用启动后自动摄取。生产环境通常保持 false，避免每次发布都触发 LLM 与向量库写入。
     */
    private boolean autoIngestOnStartup = false;

    /**
     * 是否优先使用 LLM 生成 Wiki 页面；若关闭或 LLM 调用失败，会使用抽取式规则生成可调试的 Markdown。
     */
    private boolean llmGenerationEnabled = true;

    /**
     * Wiki 页面写入向量库前的 token chunk 大小。Wiki 页已是结构化知识，块可以比传统 RAG 稍大。
     */
    private int chunkSize = 800;

    /**
     * 单次索引允许的最大 chunk 数，防止异常大文档导致向量写入失控。
     */
    private int maxNumChunks = 500;

    /**
     * 默认检索条数，对应旧系统 top_k 默认值。
     */
    private int defaultTopK = 3;

    /**
     * API 允许的最大检索条数，避免前端误传过大值导致 prompt 过长。
     */
    private int maxTopK = 10;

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

    public boolean isLlmGenerationEnabled() {
        return llmGenerationEnabled;
    }

    public void setLlmGenerationEnabled(boolean llmGenerationEnabled) {
        this.llmGenerationEnabled = llmGenerationEnabled;
    }

    public int getChunkSize() {
        return chunkSize;
    }

    public void setChunkSize(int chunkSize) {
        this.chunkSize = chunkSize;
    }

    public int getMaxNumChunks() {
        return maxNumChunks;
    }

    public void setMaxNumChunks(int maxNumChunks) {
        this.maxNumChunks = maxNumChunks;
    }

    public int getDefaultTopK() {
        return defaultTopK;
    }

    public void setDefaultTopK(int defaultTopK) {
        this.defaultTopK = defaultTopK;
    }

    public int getMaxTopK() {
        return maxTopK;
    }

    public void setMaxTopK(int maxTopK) {
        this.maxTopK = maxTopK;
    }
}
