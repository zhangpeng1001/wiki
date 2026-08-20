package com.tudou.agent.wiki.controller;

import java.util.List;

import com.tudou.agent.wiki.dto.IngestFullResult;
import com.tudou.agent.wiki.dto.IngestStepResult;
import com.tudou.agent.wiki.dto.WikiPageDetail;
import com.tudou.agent.wiki.dto.WikiPageInfo;
import com.tudou.agent.wiki.service.PdfParseService;
import com.tudou.agent.wiki.service.SourcePageCompileService;
import com.tudou.agent.wiki.service.TopicPageGenerateService;
import com.tudou.agent.wiki.service.WikiIndexGenerateService;
import com.tudou.agent.wiki.service.WikiIngestOrchestratorService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

/**
 * Wiki 管理控制器。
 *
 * <p>提供 Wiki 分步摄取（4 个独立端点 + 一键端点）与页面浏览/详情接口。</p>
 *
 * <p>分步摄取设计：每一步对应一个 Service，便于排查问题与按需执行。</p>
 * <ul>
 *   <li>Step 1: {@code POST /api/wiki/ingest/parse-pdfs} — PDF 解析（带 SHA-256 缓存）</li>
 *   <li>Step 2: {@code POST /api/wiki/ingest/compile-sources} — LLM 编译来源页</li>
 *   <li>Step 3: {@code POST /api/wiki/ingest/generate-topics} — LLM 生成主题页</li>
 *   <li>Step 4: {@code POST /api/wiki/ingest/generate-index} — 生成 INDEX/AGENTS/log</li>
 *   <li>一键: {@code POST /api/wiki/ingest} — 按序执行 1→2→3→4</li>
 * </ul>
 */
@RestController
@RequestMapping("/api/wiki")
public class WikiController {

    private static final Logger log = LoggerFactory.getLogger(WikiController.class);

    private final PdfParseService pdfParseService;
    private final SourcePageCompileService sourcePageCompileService;
    private final TopicPageGenerateService topicPageGenerateService;
    private final WikiIndexGenerateService wikiIndexGenerateService;
    private final WikiIngestOrchestratorService ingestOrchestratorService;

    public WikiController(PdfParseService pdfParseService,
                          SourcePageCompileService sourcePageCompileService,
                          TopicPageGenerateService topicPageGenerateService,
                          WikiIndexGenerateService wikiIndexGenerateService,
                          WikiIngestOrchestratorService ingestOrchestratorService) {
        this.pdfParseService = pdfParseService;
        this.sourcePageCompileService = sourcePageCompileService;
        this.topicPageGenerateService = topicPageGenerateService;
        this.wikiIndexGenerateService = wikiIndexGenerateService;
        this.ingestOrchestratorService = ingestOrchestratorService;
    }

    /**
     * 一键摄取：按序执行 4 步。
     *
     * @param rebuild 是否强制重建（忽略缓存，重新解析 PDF + 重新编译 Wiki）。
     * @return 各步骤结果汇总。
     */
    @PostMapping("/ingest")
    public IngestFullResult ingestAll(@RequestParam(defaultValue = "false") boolean rebuild) {
        log.info("/api/wiki/ingest: 一键摄取, rebuild={}", rebuild);
        try {
            IngestFullResult result = ingestOrchestratorService.ingestAll(rebuild);
            log.info("一键摄取完成: status={}, sourceCount={}, wikiPageCount={}, steps={}",
                    result.status(), result.sourceCount(), result.wikiPageCount(),
                    result.steps() == null ? 0 : result.steps().size());
            return result;
        } catch (Exception ex) {
            log.error("一键摄取失败: rebuild={}, error={}", rebuild, ex.getMessage(), ex);
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR,
                    "Wiki 摄取失败: " + ex.getMessage(), ex);
        }
    }

    /**
     * Step 1: PDF 解析（带 SHA-256 缓存）。
     *
     * @param forceReparse 是否强制忽略缓存重新解析。
     * @return 解析结果。
     */
    @PostMapping("/ingest/parse-pdfs")
    public IngestStepResult parsePdfs(@RequestParam(defaultValue = "false") boolean forceReparse) {
        log.info("/api/wiki/ingest/parse-pdfs: forceReparse={}", forceReparse);
        try {
            PdfParseService.ParseAllResult result = pdfParseService.parseAll(forceReparse);
            IngestStepResult stepResult = new IngestStepResult(
                    "parse-pdfs", "ok",
                    String.format("解析 %d 份 PDF（缓存命中 %d）",
                            result.documents().size(), result.cacheHits()),
                    result.documents().size(), false, result.cacheHits());
            log.info("Step 1 完成: {}", stepResult);
            return stepResult;
        } catch (Exception ex) {
            log.error("Step 1 PDF 解析失败: error={}", ex.getMessage(), ex);
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR,
                    "PDF 解析失败: " + ex.getMessage(), ex);
        }
    }

    /**
     * Step 2: LLM 编译来源页。
     *
     * @param rebuild 是否强制重新编译（忽略 SHA-256 复用）。
     * @return 编译结果。
     */
    @PostMapping("/ingest/compile-sources")
    public IngestStepResult compileSources(@RequestParam(defaultValue = "false") boolean rebuild) {
        log.info("/api/wiki/ingest/compile-sources: rebuild={}", rebuild);
        try {
            // 复用 Step 1 的解析结果（命中缓存，几乎零成本）。
            PdfParseService.ParseAllResult parseResult = pdfParseService.parseAll(rebuild);
            var pages = sourcePageCompileService.compileAll(parseResult.documents(), rebuild);
            IngestStepResult stepResult = new IngestStepResult(
                    "compile-sources", "ok",
                    String.format("编译 %d 个来源页", pages.size()),
                    pages.size(), false, 0);
            log.info("Step 2 完成: {}", stepResult);
            return stepResult;
        } catch (Exception ex) {
            log.error("Step 2 来源页编译失败: error={}", ex.getMessage(), ex);
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR,
                    "来源页编译失败: " + ex.getMessage(), ex);
        }
    }

    /**
     * Step 3: LLM 生成主题页。
     *
     * @param rebuild 是否强制重新生成（忽略 source_fingerprint 复用，重新调用 LLM）。
     * @return 主题页生成结果。
     */
    @PostMapping("/ingest/generate-topics")
    public IngestStepResult generateTopics(@RequestParam(defaultValue = "false") boolean rebuild) {
        log.info("/api/wiki/ingest/generate-topics: rebuild={}", rebuild);
        try {
            // 复用 Step 2 的来源页（重新解析 + 重新编译，命中缓存）。
            PdfParseService.ParseAllResult parseResult = pdfParseService.parseAll(false);
            var sourcePages = sourcePageCompileService.compileAll(parseResult.documents(), false);
            var topicPages = topicPageGenerateService.generateAll(sourcePages, rebuild);
            IngestStepResult stepResult = new IngestStepResult(
                    "generate-topics", "ok",
                    String.format("生成 %d 个主题页", topicPages.size()),
                    topicPages.size(), false, 0);
            log.info("Step 3 完成: {}", stepResult);
            return stepResult;
        } catch (Exception ex) {
            log.error("Step 3 主题页生成失败: error={}", ex.getMessage(), ex);
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR,
                    "主题页生成失败: " + ex.getMessage(), ex);
        }
    }

    /**
     * Step 4: 生成 INDEX.md/AGENTS.md/log.md。
     *
     * @return 索引生成结果。
     */
    @PostMapping("/ingest/generate-index")
    public IngestStepResult generateIndex() {
        log.info("/api/wiki/ingest/generate-index");
        try {
            // 复用前 3 步结果（命中缓存）；Step 3 传 rebuild=false 让其复用 source_fingerprint。
            PdfParseService.ParseAllResult parseResult = pdfParseService.parseAll(false);
            var sourcePages = sourcePageCompileService.compileAll(parseResult.documents(), false);
            var topicPages = topicPageGenerateService.generateAll(sourcePages, false);
            int indexFiles = wikiIndexGenerateService.generateAll(
                    parseResult.documents(), sourcePages, topicPages);
            IngestStepResult stepResult = new IngestStepResult(
                    "generate-index", "ok",
                    String.format("生成 %d 个索引文件", indexFiles),
                    indexFiles, false, 0);
            log.info("Step 4 完成: {}", stepResult);
            return stepResult;
        } catch (Exception ex) {
            log.error("Step 4 索引生成失败: error={}", ex.getMessage(), ex);
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR,
                    "索引生成失败: " + ex.getMessage(), ex);
        }
    }

    /**
     * 列出全部 Wiki 页面（含 frontmatter 元信息）。
     *
     * @return 页面列表。
     */
    @GetMapping(value = "/pages", params = "!pageId")
    public List<WikiPageInfo> listPages() {
        log.info("/api/wiki/pages: 列出 Wiki 页面");
        return wikiIndexGenerateService.listWikiPages();
    }

    /**
     * 查看指定 Wiki 页面详情。
     *
     * <p>这里把 {@code pageId} 设计为 query 参数，而不是路径参数。
     * 原因是 pageId 的业务语义本身就是“相对路径去掉扩展名”，典型值如
     * {@code sources/part2_检测点}、{@code topics/空间基准与坐标系}。
     * 如果继续使用 {@code /pages/{pageId}}，中间的 {@code /} 会被 Web 路由层当成新的路径层级，
     * 导致前端即使做了 URL 编码，也仍可能出现 404、pageId 被截断，或者不同容器/代理表现不一致。
     * 改成 query 参数后，前后端都能按“单个字符串值”稳定传递该字段。</p>
     *
     * @param pageId 页面 ID（相对路径去扩展名，如 sources/part2_检测点）。
     * @return 页面详情（元信息 + Markdown 完整内容）。
     */
    @GetMapping(value = "/pages", params = "pageId")
    public WikiPageDetail getPage(@RequestParam String pageId) {
        log.info("/api/wiki/pages?pageId={}: 查看页面详情", pageId);
        return readPageDetail(pageId);
    }

    /**
     * 兼容旧版前端仍在使用的路径参数访问方式。
     *
     * <p>注意：该映射只适合不包含 {@code /} 的简单 pageId。
     * 对 sources/...、topics/... 这类分层 ID，调用方必须使用 query 参数版本，
     * 否则 servlet 路由在进入控制器前就已经把路径拆段，无法还原出原始 pageId。</p>
     */
    @GetMapping("/pages/{pageId}")
    public WikiPageDetail getPageCompat(@PathVariable String pageId) {
        log.info("/api/wiki/pages/{}: 兼容模式查看页面详情", pageId);
        return readPageDetail(pageId);
    }

    /**
     * 统一封装页面详情读取与 404 处理，避免 query/path 两种入口出现行为分叉。
     */
    private WikiPageDetail readPageDetail(String pageId) {
        WikiPageDetail detail = wikiIndexGenerateService.readWikiPage(pageId);
        if (detail == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Wiki 页面不存在: " + pageId);
        }
        return detail;
    }
}
