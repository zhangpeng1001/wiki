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
     * 单份 PDF 喂给 LLM 的最大字符数（每块）。超过该值会按块切分后分别编译，再由 LLM 合并。
     */
    private int llmChunkSize = 12000;

    /**
     * LLM 单次调用超时时间（秒）。超时后会触发重试，重试耗尽则降级为抽取式。
     */
    private int llmCallTimeoutSeconds = 90;

    /**
     * LLM 调用失败后的最大重试次数。0 表示不重试，直接降级。
     */
    private int llmMaxRetries = 2;

    /**
     * LLM 重试间隔基础值（毫秒）。采用指数退避：第 N 次重试等待 retryBackoffMs * 2^(N-1)。
     */
    private int llmRetryBackoffMs = 3000;

    /**
     * 是否并行编译来源页（基于 Java 21 虚拟线程）。显著提升多 PDF 场景的总体吞吐。
     */
    private boolean parallelSourcePageEnabled = true;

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

    /**
     * Milvus 向量数据库连接配置。
     *
     * <p>参考 springAI 项目 QualitySchemeProperties.Milvus 的设计：使用 URI 方式连接，
     * 避免 spring-ai-starter-vector-store-milvus 自动配置在 Spring Boot 4.1 下
     * host/port 绑定失效、回退到 localhost:19530 的问题。</p>
     */
    private Milvus milvus = new Milvus();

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

    public int getLlmChunkSize() {
        return llmChunkSize;
    }

    public void setLlmChunkSize(int llmChunkSize) {
        this.llmChunkSize = llmChunkSize;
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

    public boolean isParallelSourcePageEnabled() {
        return parallelSourcePageEnabled;
    }

    public void setParallelSourcePageEnabled(boolean parallelSourcePageEnabled) {
        this.parallelSourcePageEnabled = parallelSourcePageEnabled;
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

    public Milvus getMilvus() {
        return milvus;
    }

    public void setMilvus(Milvus milvus) {
        this.milvus = milvus;
    }

    /**
     * Milvus 向量数据库连接配置。
     *
     * <p>字段与 springAI 项目 QualitySchemeProperties.Milvus 保持一致，
     * 通过 {@code quality.wiki.milvus.*} 绑定。</p>
     */
    public static class Milvus {
        /** Milvus 连接地址，例如 http://milvus-dev1.e-tudou.com:19530 */
        private String uri = "http://localhost:19530";
        /** 数据库名称 */
        private String databaseName = "default";
        /** Collection 名称 */
        private String collectionName = "quality_scheme_llm_wiki";
        /** 嵌入向量维度（Qwen3-Embedding-0.6B 输出 1024 维） */
        private int embeddingDimension = 1024;
        /** 索引类型 */
        private String indexType = "IVF_FLAT";
        /** 相似度度量类型 */
        private String metricType = "COSINE";
        /** 首次使用时是否自动创建 collection schema */
        private boolean initializeSchema = true;

        public String getUri() { return uri; }
        public void setUri(String uri) { this.uri = uri; }
        public String getDatabaseName() { return databaseName; }
        public void setDatabaseName(String databaseName) { this.databaseName = databaseName; }
        public String getCollectionName() { return collectionName; }
        public void setCollectionName(String collectionName) { this.collectionName = collectionName; }
        public int getEmbeddingDimension() { return embeddingDimension; }
        public void setEmbeddingDimension(int embeddingDimension) { this.embeddingDimension = embeddingDimension; }
        public String getIndexType() { return indexType; }
        public void setIndexType(String indexType) { this.indexType = indexType; }
        public String getMetricType() { return metricType; }
        public void setMetricType(String metricType) { this.metricType = metricType; }
        public boolean isInitializeSchema() { return initializeSchema; }
        public void setInitializeSchema(boolean initializeSchema) { this.initializeSchema = initializeSchema; }
    }
}
