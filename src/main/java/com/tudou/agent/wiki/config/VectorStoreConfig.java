package com.tudou.agent.wiki.config;

import java.net.URI;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import io.milvus.client.MilvusServiceClient;
import io.milvus.param.ConnectParam;
import io.milvus.param.IndexType;
import io.milvus.param.MetricType;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.ai.vectorstore.milvus.MilvusVectorStore;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.config.BeanFactoryPostProcessor;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Lazy;

/**
 * 向量库（Milvus）容错配置。
 *
 * <h3>解决的核心问题</h3>
 * <p>Spring AI Milvus 自动配置会在容器启动阶段 <b>急切（eager）</b> 地实例化
 * {@code milvusClient}，并在构造时立即建立 gRPC 连接。若 Milvus 不可达（开发机无服务、
 * 网络不通、配置误写等），会抛出 {@code DEADLINE_EXCEEDED / Connection refused}，直接
 * 导致 Spring 上下文刷新失败，<b>应用无法启动</b>。</p>
 *
 * <h3>本配置的修复策略（三层防御）</h3>
 * <ol>
 *   <li><b>Bean 定义级 Lazy：</b>通过 {@link BeanFactoryPostProcessor} 扫描所有与 Milvus /
 *       VectorStore 相关的 Bean 定义，把它们的 {@code lazyInit} 标志设为 {@code true}。
 *       这样 Spring 启动时只会注册 Bean 定义，不会提前触发 Milvus 连接。</li>
 *   <li><b>注入点级 Lazy：</b>下游 Service（WikiIndexService 等）构造 VectorStore 参数统一
 *       加 {@link Lazy}，确保首次调用时才走真实初始化路径；配合调用方 try-catch，
 *       即使初始化失败也只影响单次请求，不影响应用存活。</li>
 *   <li><b>运行时可达性探测：</b>暴露 {@link MilvusAvailability} 工具，允许 RuntimeInitializer、
 *       HealthController 等先判定 Milvus 是否可用再决定是否触发索引/检索，避免长超时。</li>
 * </ol>
 *
 * <h3>配置兼容说明</h3>
 * <p>参考 springAI 项目（已验证可用）的做法：改用核心模块 {@code spring-ai-milvus-store}
 * 手动创建 {@link MilvusServiceClient}（通过 {@link ConnectParam.Builder#withUri(String)}
 * 显式指定连接地址）和 {@link MilvusVectorStore}，不再依赖 starter 自动配置。
 * 连接参数统一绑定在 {@code quality.wiki.milvus.*} 下，避免 Spring Boot 4.1 下
 * {@code spring.ai.vectorstore.milvus.host/port} 绑定失效、回退到 localhost 的问题。</p>
 */
@Configuration
public class VectorStoreConfig {

    private static final Logger log = LoggerFactory.getLogger(VectorStoreConfig.class);

    /**
     * 将 Milvus 与 VectorStore 相关的 Bean 定义全部标记为懒加载。
     *
     * <p>注意：这里用 <b>字符串匹配</b> 识别 Bean 名，而不是直接 import 具体 AutoConfiguration 类，
     * 目的是避免对 Spring AI 内部实现产生编译期强依赖（未来版本改名不会导致编译失败）。
     * 匹配范围：名字包含 milvus / Milvus / vectorStore / VectorStore 的全部 Bean 定义。</p>
     *
     * @return BeanFactoryPostProcessor 在 Bean 实例化前修改 BeanDefinition 属性。
     */
    @Bean
    public static BeanFactoryPostProcessor milvusLazyInitPostProcessor() {
        return beanFactory -> {
            int patched = 0;
            for (String beanName : beanFactory.getBeanDefinitionNames()) {
                String lower = beanName.toLowerCase();
                if (lower.contains("milvus") || lower.contains("vectorstore")) {
                    var bd = beanFactory.getBeanDefinition(beanName);
                    if (!bd.isLazyInit()) {
                        bd.setLazyInit(true);
                        patched++;
                        log.debug("已将 Milvus 相关 Bean 设置为懒加载: beanName={}", beanName);
                    }
                }
            }
            log.info("Milvus/VectorStore 懒加载处理完成: 共调整 lazyInit Bean 数={}", patched);
        };
    }

    /**
     * 创建 Milvus 服务客户端（手动配置，参考 springAI 项目 QualitySchemeConfig）。
     *
     * <p>使用 {@link ConnectParam.Builder#withUri(String)} 显式指定连接地址，
     * 避免 starter 自动配置在 Spring Boot 4.1 下 host/port 绑定失效、
     * 回退到 localhost:19530 的问题。</p>
     *
     * <p>Bean 名 {@code milvusServiceClient} 含 "milvus"，会被
     * {@link #milvusLazyInitPostProcessor()} 设为懒加载，启动阶段不建立 gRPC 连接。</p>
     *
     * @param props 质检业务配置（含 quality.wiki.milvus.* 连接参数）
     * @return MilvusServiceClient 实例
     */
    @Bean
    public MilvusServiceClient milvusServiceClient(QualityWikiProperties props) {
        QualityWikiProperties.Milvus cfg = props.getMilvus();
        String uri = cfg.getUri();
        log.info("创建 MilvusServiceClient: uri={}, database={}", uri, cfg.getDatabaseName());

        // 与 springAI 项目一致：仅设置 uri，不设置认证信息（免认证实例）
        ConnectParam connectParam = ConnectParam.newBuilder()
                .withUri(uri)
                .build();

        MilvusServiceClient client = new MilvusServiceClient(connectParam);
        log.info("MilvusServiceClient 创建成功: uri={}", uri);
        return client;
    }

    /**
     * 创建质检 LLM Wiki 专用的 Milvus 向量存储 Bean（手动配置，参考 springAI 项目）。
     *
     * <p>指向 collection={@code quality_scheme_llm_wiki}，database={@code kernel_data_platform}，
     * 使用 COSINE 相似度 + IVF_FLAT 索引，与 springAI 项目配置一致。</p>
     *
     * <p>Bean 名 {@code vectorStore} 含 "vectorstore"，会被
     * {@link #milvusLazyInitPostProcessor()} 设为懒加载，首次调用时才触发
     * Milvus 连接与 schema 初始化；配合 {@link MilvusAvailability} 的 try-catch，
     * 即使 Milvus 不可达也只影响单次探测，不阻断应用启动。</p>
     *
     * @param client          Milvus 服务客户端
     * @param embeddingModel  嵌入模型（由 Spring AI OpenAI starter 自动配置）
     * @param props           质检业务配置
     * @return MilvusVectorStore 实例（实现 VectorStore 接口）
     */
    @Bean
    public MilvusVectorStore vectorStore(MilvusServiceClient client,
                                         EmbeddingModel embeddingModel,
                                         QualityWikiProperties props) {
        QualityWikiProperties.Milvus cfg = props.getMilvus();
        String collectionName = cfg.getCollectionName();
        String databaseName = cfg.getDatabaseName();
        int embeddingDimension = cfg.getEmbeddingDimension();
        // 字符串配置转为枚举，兼容大小写
        IndexType indexType = IndexType.valueOf(cfg.getIndexType().toUpperCase());
        MetricType metricType = MetricType.valueOf(cfg.getMetricType().toUpperCase());

        log.info("创建 MilvusVectorStore: collection={}, database={}, dimension={}, indexType={}, metricType={}, initializeSchema={}",
                collectionName, databaseName, embeddingDimension, indexType, metricType, cfg.isInitializeSchema());

        // 与 springAI 项目一致的 Builder 模式
        MilvusVectorStore vectorStore = MilvusVectorStore.builder(client, embeddingModel)
                .collectionName(collectionName)
                .databaseName(databaseName)
                .embeddingDimension(embeddingDimension)
                .indexType(indexType)
                .metricType(metricType)
                .initializeSchema(cfg.isInitializeSchema())
                .build();

        log.info("MilvusVectorStore 创建成功: collection={}, database={}", collectionName, databaseName);
        return vectorStore;
    }

    /**
     * Milvus 可达性助手。
     *
     * <p>统一封装“Milvus 是否可用”的探测逻辑：第一次调用会实际触发 {@link VectorStore}
     * 懒初始化（若此前未初始化），并缓存探测结果，避免每次健康检查都重复建立连接。</p>
     */
    @Bean
    public MilvusAvailability milvusAvailability(ObjectProvider<VectorStore> vectorStoreProvider) {
        return new MilvusAvailability(vectorStoreProvider);
    }

    /**
     * Milvus 可达性状态封装。
     *
     * <p>设计为普通类（而非接口）便于在 Controller / Initializer / Service 中直接使用。
     * 探测结果一次性缓存（失败或成功都缓存），重启才能重置，避免反复重连冲击 Milvus。</p>
     */
    public static class MilvusAvailability {

        private final ObjectProvider<VectorStore> vectorStoreProvider;
        private final AtomicBoolean probed = new AtomicBoolean(false);
        private final AtomicReference<Boolean> available = new AtomicReference<>(null);
        private final AtomicReference<String> lastError = new AtomicReference<>(null);

        public MilvusAvailability(ObjectProvider<VectorStore> vectorStoreProvider) {
            this.vectorStoreProvider = vectorStoreProvider;
        }

        /**
         * 判定 Milvus 当前是否可用（结果会缓存）。
         *
         * @return true 表示 Milvus 可达且向量库至少可以执行一次空检索；false 表示不可用。
         */
        public boolean isAvailable() {
            if (probed.get()) {
                Boolean cached = available.get();
                return cached != null && cached;
            }
            synchronized (this) {
                if (probed.get()) {
                    Boolean cached = available.get();
                    return cached != null && cached;
                }
                try {
                    VectorStore vs = vectorStoreProvider.getIfAvailable();
                    if (vs == null) {
                        lastError.set("VectorStore Bean 不存在（可能未配置 Milvus starter）");
                        available.set(false);
                        return false;
                    }
                    // 触发一次真实的空检索，验证连接 + collection 均可用。
                    vs.similaritySearch(org.springframework.ai.vectorstore.SearchRequest.builder()
                            .query("probe")
                            .topK(1)
                            .build());
                    available.set(true);
                    lastError.set(null);
                    log.info("Milvus 可达性探测: 成功");
                } catch (Exception ex) {
                    available.set(false);
                    lastError.set(ex.getMessage());
                    log.warn("Milvus 可达性探测: 失败, error={}", ex.getMessage());
                } finally {
                    probed.set(true);
                }
                Boolean result = available.get();
                return result != null && result;
            }
        }

        /**
         * 最近一次探测失败的错误信息；成功时返回 null。
         */
        public String getLastError() {
            return lastError.get();
        }

        /**
         * 强制重置缓存，下次 {@link #isAvailable()} 会重新探测。
         * （供运维手动修复 Milvus 后通过 API 触发重连使用。）
         */
        public void reset() {
            probed.set(false);
            available.set(null);
            lastError.set(null);
            log.info("Milvus 可达性探测缓存已重置");
        }

        /**
         * 从形如 {@code http://host:port} 的 URI 中解析 host，便于日志打印。
         * 解析失败时回退为传入的默认值。
         */
        public static String parseHost(String uri, String defaultValue) {
            if (uri == null || uri.isBlank()) {
                return defaultValue;
            }
            try {
                URI u = URI.create(uri.trim());
                String h = u.getHost();
                return (h != null && !h.isBlank()) ? h : defaultValue;
            } catch (Exception ex) {
                return defaultValue;
            }
        }

        /**
         * 从形如 {@code http://host:port} 的 URI 中解析 port；缺省时回退到 19530。
         */
        public static int parsePort(String uri, int defaultValue) {
            if (uri == null || uri.isBlank()) {
                return defaultValue;
            }
            try {
                URI u = URI.create(uri.trim());
                int p = u.getPort();
                return p > 0 ? p : defaultValue;
            } catch (Exception ex) {
                return defaultValue;
            }
        }
    }
}
