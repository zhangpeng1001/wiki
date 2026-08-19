package com.tudou.agent.wiki.config;

import java.nio.file.Files;
import java.nio.file.Path;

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
 */
@Component
public class WikiRuntimeInitializer implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(WikiRuntimeInitializer.class);

    private final QualityWikiProperties properties;
    private final WikiIngestService ingestService;

    public WikiRuntimeInitializer(QualityWikiProperties properties, WikiIngestService ingestService) {
        this.properties = properties;
        this.ingestService = ingestService;
    }

    @Override
    public void run(ApplicationArguments args) {
        Path wikiDir = properties.getWikiDir().toAbsolutePath().normalize();
        boolean wikiExists = Files.isDirectory(wikiDir) && wikiIndexHasContent(wikiDir);

        if (properties.isAutoIngestOnStartup()) {
            log.info("auto-ingest-on-startup=true，启动时自动摄取 Wiki");
            try {
                ingestService.ingest(false);
            } catch (Exception ex) {
                // 启动摄取失败不阻断应用启动，记录错误后继续，便于通过 API 手动重试。
                log.error("启动时自动摄取失败，请通过 POST /api/wiki/ingest 手动重试: error={}", ex.getMessage(), ex);
            }
            return;
        }

        if (!wikiExists) {
            log.warn("Wiki 目录为空或不存在，请通过 POST /api/wiki/ingest 触发首次摄取: wikiDir={}", wikiDir);
        } else {
            log.info("Wiki 目录已就绪: wikiDir={}（如需重建请调用 POST /api/wiki/ingest?rebuild=true）", wikiDir);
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
