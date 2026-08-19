package com.tudou.agent.wiki.service;

import java.time.Instant;
import java.util.List;

import com.tudou.agent.wiki.config.QualityWikiProperties;
import com.tudou.agent.wiki.config.VectorStoreConfig.MilvusAvailability;
import com.tudou.agent.wiki.domain.StandardDocument;
import com.tudou.agent.wiki.domain.WikiPage;
import com.tudou.agent.wiki.dto.WikiIngestResult;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.util.StopWatch;

/**
 * Wiki 摄取编排服务。
 *
 * <p>编排 LLM Wiki 的完整摄取流程：加载原始 PDF → manifest 幂等判断 → 编译 Wiki →
 * 索引到 Milvus → 写入清单。对应原 LlamaIndex 系统的 {@code index_persistence.build_and_persist_index}
 * 与 {@code web.init_runtime} 职责。</p>
 *
 * <p>关键决策逻辑：</p>
 * <ol>
 *   <li>{@code rebuild=true}：清空并重新编译 Wiki，重建向量索引。</li>
 *   <li>{@code rebuild=false} 且 PDF SHA-256 未变化：跳过编译，仅扫描现有 Wiki 页入索引
 *       （复用已编译成果，减少 LLM 调用成本）。</li>
 *   <li>{@code rebuild=false} 且 PDF 有变化：重新编译全部 Wiki。</li>
 * </ol>
 */
@Service
public class WikiIngestService {

    private static final Logger log = LoggerFactory.getLogger(WikiIngestService.class);

    private final QualityWikiProperties properties;
    private final StandardDocumentLoader documentLoader;
    private final WikiGeneratorService wikiGeneratorService;
    private final WikiIndexService wikiIndexService;
    private final WikiManifestService manifestService;
    private final MilvusAvailability milvusAvailability;

    public WikiIngestService(QualityWikiProperties properties,
                             StandardDocumentLoader documentLoader,
                             WikiGeneratorService wikiGeneratorService,
                             WikiIndexService wikiIndexService,
                             WikiManifestService manifestService,
                             MilvusAvailability milvusAvailability) {
        this.properties = properties;
        this.documentLoader = documentLoader;
        this.wikiGeneratorService = wikiGeneratorService;
        this.wikiIndexService = wikiIndexService;
        this.manifestService = manifestService;
        this.milvusAvailability = milvusAvailability;
    }

    /**
     * 执行 Wiki 摄取流程。
     *
     * @param rebuild 是否强制重建（清空并重新编译 Wiki、重建向量索引）。
     * @return 摄取结果，含状态、PDF 数、Wiki 页数、索引 chunk 数、是否跳过。
     */
    public WikiIngestResult ingest(boolean rebuild) {
        StopWatch stopWatch = new StopWatch("wiki-ingest");
        stopWatch.start();
        log.info("开始 Wiki 摄取: rebuild={}, knowledgeBaseId={}",
                rebuild, properties.getKnowledgeBaseId());

        // 0. 前置检查：Milvus 不可达时立即返回，避免白跑 PDF 加载 + LLM 编译流程。
        if (!milvusAvailability.isAvailable()) {
            stopWatch.stop();
            String err = "Milvus 不可达，无法写入向量索引（lastError="
                    + milvusAvailability.getLastError()
                    + "）。请确认配置后通过 POST /api/wiki/ingest 重试，或调用 MilvusAvailability.reset() 重置探测缓存。";
            log.error("Wiki 摄取中止: {}", err);
            return new WikiIngestResult("milvus_unavailable", err, 0, 0, -1, false,
                    buildLogEntry("milvus_unavailable", List.of(), 0, -1));
        }

        // 1. 加载原始 PDF。
        List<StandardDocument> documents = documentLoader.loadAll();

        // 2. manifest 幂等判断：非重建且来源未变化时跳过编译。
        boolean sourcesUnchanged = !rebuild && manifestService.sourcesUnchanged(documents);
        if (sourcesUnchanged) {
            log.info("PDF 来源未变化，跳过 Wiki 编译，仅重新索引现有 Wiki 页");
            int indexed = wikiIndexService.indexWikiPages();
            stopWatch.stop();
            log.info("Wiki 摄取完成（跳过编译）: indexedChunks={}, elapsedMs={}",
                    indexed, stopWatch.getTotalTimeMillis());
            return new WikiIngestResult("skipped",
                    "PDF 来源未变化，已跳过编译并重新索引现有 Wiki 页面",
                    documents.size(), countExistingWikiPages(), indexed, true,
                    buildLogEntry("skipped", documents, 0, indexed));
        }

        // 3. 编译 Wiki（PDF → Markdown）。
        List<WikiPage> wikiPages = wikiGeneratorService.generate(documents);

        // 4. 索引 Wiki 页面到 Milvus。
        int indexedChunks = wikiIndexService.indexWikiPages();

        // 5. 写入 manifest（记录来源哈希，供下次幂等判断）。
        manifestService.write(documents, wikiPages.size(), indexedChunks);

        stopWatch.stop();
        log.info("Wiki 摄取完成（全量编译）: wikiPages={}, indexedChunks={}, elapsedMs={}",
                wikiPages.size(), indexedChunks, stopWatch.getTotalTimeMillis());
        return new WikiIngestResult("ok",
                rebuild ? "Wiki 已重建并完成索引" : "Wiki 已编译并完成索引",
                documents.size(), wikiPages.size(), indexedChunks, false,
                buildLogEntry(rebuild ? "rebuild" : "ingest", documents, wikiPages.size(), indexedChunks));
    }

    /**
     * 统计现有 Wiki 页面数（跳过编译时用于结果展示）。
     */
    private int countExistingWikiPages() {
        try {
            return wikiIndexService.scanWikiPageCount();
        } catch (Exception ex) {
            log.warn("统计现有 Wiki 页面数失败: error={}", ex.getMessage());
            return 0;
        }
    }

    /**
     * 构造写入 log.md 的日志条目标题。
     */
    private String buildLogEntry(String action, List<StandardDocument> documents,
                                 int wikiPageCount, int indexedChunks) {
        return "[%s] %s | pdf=%d | wikiPages=%d | chunks=%d"
                .formatted(Instant.now(), action, documents.size(), wikiPageCount, indexedChunks);
    }
}
