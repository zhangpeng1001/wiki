package com.tudou.agent.wiki.controller;

import java.util.List;
import java.util.Map;

import com.tudou.agent.wiki.dto.WikiIngestResult;
import com.tudou.agent.wiki.dto.WikiPageDetail;
import com.tudou.agent.wiki.dto.WikiPageInfo;
import com.tudou.agent.wiki.service.WikiIndexService;
import com.tudou.agent.wiki.service.WikiIngestService;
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
 * <p>提供 Wiki 摄取/重建、页面浏览与详情查看接口。</p>
 */
@RestController
@RequestMapping("/api/wiki")
public class WikiController {

    private static final Logger log = LoggerFactory.getLogger(WikiController.class);

    private final WikiIngestService ingestService;
    private final WikiIndexService indexService;

    public WikiController(WikiIngestService ingestService, WikiIndexService indexService) {
        this.ingestService = ingestService;
        this.indexService = indexService;
    }

    /**
     * 触发 Wiki 摄取或重建。
     *
     * @param rebuild 是否强制重建（清空并重新编译 Wiki、重建向量索引）。
     * @return 摄取结果。
     */
    @PostMapping("/ingest")
    public WikiIngestResult ingest(@RequestParam(defaultValue = "false") boolean rebuild) {
        log.info("/api/wiki/ingest: rebuild={}", rebuild);
        try {
            WikiIngestResult result = ingestService.ingest(rebuild);
            log.info("摄取完成: status={}, skipped={}, wikiPages={}, chunks={}",
                    result.status(), result.skipped(), result.wikiPageCount(), result.indexedDocumentCount());
            return result;
        } catch (Exception ex) {
            log.error("Wiki 摄取失败: rebuild={}, error={}", rebuild, ex.getMessage(), ex);
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "Wiki 摄取失败: " + ex.getMessage(), ex);
        }
    }

    /**
     * 列出全部 Wiki 页面（含 frontmatter 元信息）。
     *
     * @return 页面列表。
     */
    @GetMapping("/pages")
    public List<WikiPageInfo> listPages() {
        log.info("/api/wiki/pages: 列出 Wiki 页面");
        return indexService.listWikiPages();
    }

    /**
     * 查看指定 Wiki 页面详情。
     *
     * @param pageId 页面 ID（相对路径去扩展名，如 sources/part2_检测点）。
     * @return 页面详情（元信息 + Markdown 完整内容）。
     */
    @GetMapping("/pages/{pageId}")
    public WikiPageDetail getPage(@PathVariable String pageId) {
        log.info("/api/wiki/pages/{}: 查看页面详情", pageId);
        WikiPageDetail detail = indexService.readWikiPage(pageId);
        if (detail == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Wiki 页面不存在: " + pageId);
        }
        return detail;
    }
}
