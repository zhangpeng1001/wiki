package com.tudou.agent.wiki.config;

import java.nio.file.Files;
import java.nio.file.Path;

import com.tudou.agent.wiki.config.VectorStoreConfig.MilvusAvailability;
import com.tudou.agent.wiki.service.WikiIngestService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;

/**
 * Wiki 运行时初始化器。
 *
 * <p>对应原 LlamaIndex 系统的 {@code web._startup}：在应用启动后根据配置决定是否自动摄取。</p>
 *
 * <ul>
 *   <li>{@code quality.wiki.auto-ingest-on-startup=true}：启动时自动触发摄取（rebuild=false）。</li>
 *   <li>否则：仅校验 Wiki 目录是否存在，打印状态提示。</li>
 * </ul>
 *
 * <p><b>启动容错：</b>自动摄取前会先通过 {@link MilvusAvailability} 探测 Milvus 可达性。
 * 若 Milvus 不可达（例如开发环境未启动向量库），则跳过摄取并打印 WARN 日志，
 * 应用本身仍正常启动，可通过前端/API 查看 Wiki 页面内容。</p>
 */
@Component
public class WikiRuntimeInitializer implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(WikiRuntimeInitializer.class);

    private final QualityWikiProperties properties;
    private final WikiIngestService ingestService;
    private final MilvusAvailability milvusAvailability;

    public WikiRuntimeInitializer(QualityWikiProperties properties,
                                  WikiIngestService ingestService,
                                  MilvusAvailability milvusAvailability) {
        this.properties = properties;
        this.ingestService = ingestService;
        this.milvusAvailability = milvusAvailability;
    }

    @Override
    public void run(ApplicationArguments args) {
        Path wikiDir = properties.getWikiDir().toAbsolutePath().normalize();
        boolean wikiExists = Files.isDirectory(wikiDir) && wikiIndexHasContent(wikiDir);

        if (properties.isAutoIngestOnStartup()) {
            log.info("auto-ingest-on-startup=true，启动时自动摄取 Wiki");
            // 先检查 Milvus 可达性，避免卡在 gRPC 10s 超时后才失败。
            if (!milvusAvailability.isAvailable()) {
                log.warn("启动时自动摄取跳过: Milvus 不可达，无法写入向量索引。"
                                + "请确认 QUALITY_MILVUS_URI / host / port 配置正确且 Milvus 服务已启动。"
                                + "lastError={}。应用启动后可通过 POST /api/wiki/ingest 手动重试。",
                        milvusAvailability.getLastError());
            } else {
                try {
                    ingestService.ingest(false);
                } catch (Exception ex) {
                    // 启动摄取失败不阻断应用启动，记录错误后继续，便于通过 API 手动重试。
                    log.error("启动时自动摄取失败，请通过 POST /api/wiki/ingest 手动重试: error={}",
                            ex.getMessage(), ex);
                }
            }
        } else if (!wikiExists) {
            log.warn("Wiki 目录为空或不存在，请通过 POST /api/wiki/ingest 触发首次摄取: wikiDir={}", wikiDir);
        } else {
            log.info("Wiki 目录已就绪: wikiDir={}（如需重建请调用 POST /api/wiki/ingest?rebuild=true）", wikiDir);
        }

        // 额外打印 Milvus 状态摘要，方便运维在启动日志里一眼看到连接情况。
        if (milvusAvailability.isAvailable()) {
            log.info("Milvus 状态: 已连接，向量检索与索引功能可用");
        } else {
            log.warn("Milvus 状态: 未连接（lastError={}）。页面浏览/列表功能不受影响；"
                            + "调用检索/摄取 API 时会返回空结果或友好错误。",
                    milvusAvailability.getLastError());
        }
    }

    /**
     * 判断 wiki 目录是否已有 Markdown 内容。
     */
    private boolean wikiIndexHasContent(Path wikiDir) {
        try (var stream = Files.walk(wikiDir)) {
            return stream.filter(Files::isRegularFile)
                    .anyMatch(p -> p.getFileName().toString().toLowerCase().endsWith(".md"));
        } catch (Exception ex) {
            return false;
        }
    }
}
