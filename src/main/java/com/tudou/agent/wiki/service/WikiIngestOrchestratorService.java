package com.tudou.agent.wiki.service;

import java.util.ArrayList;
import java.util.List;

import com.tudou.agent.wiki.domain.StandardDocument;
import com.tudou.agent.wiki.domain.WikiPage;
import com.tudou.agent.wiki.dto.IngestFullResult;
import com.tudou.agent.wiki.dto.IngestStepResult;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.util.StopWatch;

/**
 * 一键摄取编排服务。
 *
 * <p>按顺序执行分步摄取的 4 个步骤，任一步失败即中止并返回错误信息。</p>
 *
 * <p>执行顺序：</p>
 * <ol>
 *   <li>Step 1: {@link PdfParseService#parseAll(boolean)} — PDF 解析（带 SHA-256 缓存）</li>
 *   <li>Step 2: {@link SourcePageCompileService#compileAll} — LLM 编译来源页</li>
 *   <li>Step 3: {@link TopicPageGenerateService#generateAll} — LLM 生成主题页</li>
 *   <li>Step 4: {@link WikiIndexGenerateService#generateAll} — 生成 INDEX/AGENTS/log</li>
 * </ol>
 *
 * <p>所有步骤完成后写入 manifest 用于下次复用判断。替代旧 {@code WikiIngestService}。</p>
 *
 * <p>关键约束：LLM 失败直接抛异常返回错误，不降级（用户要求）。</p>
 */
@Service
public class WikiIngestOrchestratorService {

    private static final Logger log = LoggerFactory.getLogger(WikiIngestOrchestratorService.class);

    private final PdfParseService pdfParseService;
    private final SourcePageCompileService sourcePageCompileService;
    private final TopicPageGenerateService topicPageGenerateService;
    private final WikiIndexGenerateService wikiIndexGenerateService;
    private final WikiManifestService wikiManifestService;

    public WikiIngestOrchestratorService(PdfParseService pdfParseService,
                                          SourcePageCompileService sourcePageCompileService,
                                          TopicPageGenerateService topicPageGenerateService,
                                          WikiIndexGenerateService wikiIndexGenerateService,
                                          WikiManifestService wikiManifestService) {
        this.pdfParseService = pdfParseService;
        this.sourcePageCompileService = sourcePageCompileService;
        this.topicPageGenerateService = topicPageGenerateService;
        this.wikiIndexGenerateService = wikiIndexGenerateService;
        this.wikiManifestService = wikiManifestService;
    }

    /**
     * 一键摄取：按顺序执行 4 步。
     *
     * @param rebuild 是否强制重建（强制重新解析 PDF + 重新编译 Wiki）。
     * @return 各步骤结果汇总。
     */
    public IngestFullResult ingestAll(boolean rebuild) {
        StopWatch stopWatch = new StopWatch("ingest-all");
        stopWatch.start();
        log.info("开始一键摄取: rebuild={}", rebuild);

        List<IngestStepResult> steps = new ArrayList<>(4);
        int sourceCount = 0;
        int wikiPageCount = 0;

        // ============ Step 1: PDF 解析（带 SHA-256 缓存）============
        List<StandardDocument> documents;
        int cacheHits;
        try {
            PdfParseService.ParseAllResult result = pdfParseService.parseAll(rebuild);
            documents = result.documents();
            cacheHits = result.cacheHits();
            sourceCount = documents.size();
            steps.add(new IngestStepResult(
                    "parse-pdfs", "ok",
                    String.format("解析 %d 份 PDF（缓存命中 %d）", sourceCount, cacheHits),
                    sourceCount, false, cacheHits));
            log.info("Step 1 PDF 解析完成: sourceCount={}, cacheHits={}", sourceCount, cacheHits);
        } catch (Exception ex) {
            log.error("Step 1 PDF 解析失败，中止摄取: error={}", ex.getMessage(), ex);
            steps.add(IngestStepResult.failed("parse-pdfs", "PDF 解析失败: " + ex.getMessage()));
            stopWatch.stop();
            return new IngestFullResult("failed", "Step 1 PDF 解析失败: " + ex.getMessage(),
                    sourceCount, wikiPageCount, steps, rebuild);
        }

        // ============ Step 2: 来源页编译（LLM 编译 PDF 为 Markdown）============
        List<WikiPage> sourcePages;
        try {
            sourcePages = sourcePageCompileService.compileAll(documents, rebuild);
            wikiPageCount += sourcePages.size();
            steps.add(new IngestStepResult(
                    "compile-sources", "ok",
                    String.format("编译 %d 个来源页", sourcePages.size()),
                    sourcePages.size(), false, 0));
            log.info("Step 2 来源页编译完成: sourcePages={}", sourcePages.size());
        } catch (Exception ex) {
            log.error("Step 2 来源页编译失败，中止摄取: error={}", ex.getMessage(), ex);
            steps.add(IngestStepResult.failed("compile-sources", "来源页编译失败: " + ex.getMessage()));
            stopWatch.stop();
            return new IngestFullResult("failed", "Step 2 来源页编译失败: " + ex.getMessage(),
                    sourceCount, wikiPageCount, steps, rebuild);
        }

        // ============ Step 3: 主题页生成（LLM 综合各来源页）============
        List<WikiPage> topicPages;
        try {
            topicPages = topicPageGenerateService.generateAll(sourcePages, rebuild);
            wikiPageCount += topicPages.size();
            steps.add(new IngestStepResult(
                    "generate-topics", "ok",
                    String.format("生成 %d 个主题页", topicPages.size()),
                    topicPages.size(), false, 0));
            log.info("Step 3 主题页生成完成: topicPages={}", topicPages.size());
        } catch (Exception ex) {
            log.error("Step 3 主题页生成失败，中止摄取: error={}", ex.getMessage(), ex);
            steps.add(IngestStepResult.failed("generate-topics", "主题页生成失败: " + ex.getMessage()));
            stopWatch.stop();
            return new IngestFullResult("failed", "Step 3 主题页生成失败: " + ex.getMessage(),
                    sourceCount, wikiPageCount, steps, rebuild);
        }

        // ============ Step 4: 索引与规则生成（INDEX.md/AGENTS.md/log.md）============
        try {
            int indexFiles = wikiIndexGenerateService.generateAll(documents, sourcePages, topicPages);
            steps.add(new IngestStepResult(
                    "generate-index", "ok",
                    String.format("生成 %d 个索引文件", indexFiles),
                    indexFiles, false, 0));
            log.info("Step 4 索引生成完成: indexFiles={}", indexFiles);
        } catch (Exception ex) {
            log.error("Step 4 索引生成失败，中止摄取: error={}", ex.getMessage(), ex);
            steps.add(IngestStepResult.failed("generate-index", "索引生成失败: " + ex.getMessage()));
            stopWatch.stop();
            return new IngestFullResult("failed", "Step 4 索引生成失败: " + ex.getMessage(),
                    sourceCount, wikiPageCount, steps, rebuild);
        }

        // ============ 写入 manifest（用于下次复用判断）============
        try {
            wikiManifestService.write(documents, wikiPageCount);
        } catch (Exception ex) {
            log.warn("manifest 写入失败（不影响摄取结果）: error={}", ex.getMessage(), ex);
        }

        stopWatch.stop();
        log.info("一键摄取完成: sourceCount={}, wikiPageCount={}, elapsedMs={}",
                sourceCount, wikiPageCount, stopWatch.getTotalTimeMillis());
        return new IngestFullResult("ok", "摄取完成",
                sourceCount, wikiPageCount, steps, rebuild);
    }
}
