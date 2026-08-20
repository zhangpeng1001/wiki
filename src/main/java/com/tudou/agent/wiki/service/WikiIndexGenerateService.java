package com.tudou.agent.wiki.service;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Stream;

import com.tudou.agent.wiki.config.QualityWikiProperties;
import com.tudou.agent.wiki.domain.StandardDocument;
import com.tudou.agent.wiki.domain.WikiPage;
import com.tudou.agent.wiki.dto.WikiPageDetail;
import com.tudou.agent.wiki.dto.WikiPageInfo;
import com.tudou.agent.wiki.util.MarkdownUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.util.StopWatch;

/**
 * 索引与规则生成服务（Step 4）。
 *
 * <p>分步摄取的最后一步，负责：</p>
 * <ul>
 *   <li>生成 {@code INDEX.md}：全局页面目录，列出全部来源页与主题页。</li>
 *   <li>生成 {@code AGENTS.md}：Wiki 维护规则，约束后续人工编辑与 LLM 重编译行为。</li>
 *   <li>追加 {@code log.md}：本次摄取日志（时间、文档数、页面数等）。</li>
 *   <li>提供 Wiki 页面列表（{@link #listWikiPages()}）与单页详情（{@link #readWikiPage(String)}）能力。</li>
 *   <li>统计 Wiki 页面数（{@link #scanWikiPageCount()}），供健康检查与前端状态展示。</li>
 * </ul>
 *
 * <p>该服务替代了旧 {@code WikiIndexService} 的非 RAG 部分（页面扫描、读取、统计），
 * 不再涉及向量索引与相似度检索。</p>
 */
@Service
public class WikiIndexGenerateService {

    private static final Logger log = LoggerFactory.getLogger(WikiIndexGenerateService.class);

    /**
     * 元信息文件名（不参与页面列表/总结，但仍可被读取详情）。
     */
    private static final String INDEX_FILE = "INDEX.md";
    private static final String AGENTS_FILE = "AGENTS.md";
    private static final String LOG_FILE = "log.md";

    private final QualityWikiProperties properties;

    public WikiIndexGenerateService(QualityWikiProperties properties) {
        this.properties = properties;
    }

    /**
     * 生成 INDEX.md、AGENTS.md，并追加 log.md。
     *
     * @param documents  本次摄取的标准文档列表（用于 log）。
     * @param sourcePages 已编译来源页。
     * @param topicPages 已生成主题页。
     * @return 生成的索引文件数（3：INDEX/AGENTS/log）。
     */
    public int generateAll(List<StandardDocument> documents,
                           List<WikiPage> sourcePages,
                           List<WikiPage> topicPages) {
        Path wikiDir = properties.getWikiDir().toAbsolutePath().normalize();
        StopWatch stopWatch = new StopWatch("generate-index");
        stopWatch.start();
        log.info("开始生成索引与规则: sourcePages={}, topicPages={}",
                sourcePages.size(), topicPages.size());

        try {
            Files.createDirectories(wikiDir);
        } catch (IOException ex) {
            throw new IllegalStateException("创建 Wiki 目录失败: " + wikiDir, ex);
        }

        generateIndexMd(wikiDir, sourcePages, topicPages);
        generateAgentsMd(wikiDir);
        appendLogMd(wikiDir, documents, sourcePages, topicPages);

        stopWatch.stop();
        log.info("索引与规则生成完成: files=3, elapsedMs={}", stopWatch.getTotalTimeMillis());
        return 3;
    }

    /**
     * 生成 INDEX.md：全局页面目录。
     */
    private void generateIndexMd(Path wikiDir, List<WikiPage> sourcePages, List<WikiPage> topicPages) {
        StringBuilder sb = new StringBuilder();
        sb.append("---\n");
        sb.append("title: \"Wiki 知识库索引\"\n");
        sb.append("summary: \"实景三维质检规范 LLM Wiki 全部页面目录\"\n");
        sb.append("category: \"index\"\n");
        sb.append("---\n\n");
        sb.append("# 实景三维质检规范 LLM Wiki 索引\n\n");
        sb.append("本索引由系统自动生成，列出全部已编译的 Wiki 页面。LLM 导航式问答会读取本索引选择相关页面。\n\n");

        sb.append("## 来源页（按规范部分组织）\n\n");
        if (sourcePages.isEmpty()) {
            sb.append("- 暂无来源页，请先执行 Step 2。\n");
        } else {
            for (WikiPage p : sourcePages) {
                String link = "sources/" + relativeFileName(p);
                sb.append("- [").append(p.title()).append("](").append(link).append(")");
                if (p.partNumber() != null) {
                    sb.append(" — 第").append(p.partNumber()).append("部分");
                }
                sb.append("\n");
            }
        }

        sb.append("\n## 主题页（跨文档概念综合）\n\n");
        if (topicPages.isEmpty()) {
            sb.append("- 暂无主题页，请先执行 Step 3。\n");
        } else {
            for (WikiPage p : topicPages) {
                String link = "topics/" + relativeFileName(p);
                sb.append("- [").append(p.title()).append("](").append(link).append(")\n");
            }
        }

        sb.append("\n## 维护规则\n\n");
        sb.append("- 修改 `standard/` 下 PDF 后，需重新执行摄取以重新编译 Wiki。\n");
        sb.append("- Wiki 页面 frontmatter 必须保留 `source_sha256` 字段，用于按文档粒度复用。\n");
        sb.append("- 详见 [AGENTS.md](AGENTS.md)。\n");

        Path indexPath = wikiDir.resolve(INDEX_FILE);
        writeFile(indexPath, sb.toString());
        log.info("生成 INDEX.md: path={}, sourcePages={}, topicPages={}",
                indexPath, sourcePages.size(), topicPages.size());
    }

    /**
     * 生成 AGENTS.md：Wiki 维护规则。
     */
    private void generateAgentsMd(Path wikiDir) {
        String content = """
                ---
                title: "Wiki 维护规则"
                summary: "约束 Wiki 的人工编辑与 LLM 重编译行为"
                category: "rules"
                ---

                # AGENTS.md — Wiki 维护规则

                本文件约束实景三维质检规范 LLM Wiki 的维护行为，包括人工编辑、LLM 重编译与查询使用。

                ## 1. 目录结构

                - `sources/`：来源页（每份 PDF 编译为一个 Markdown），文件名形如 `partN_名称.md`。
                - `topics/`：主题页（跨文档概念综合），文件名为主题 slug。
                - `INDEX.md`：全局页面目录（自动生成，请勿手工编辑）。
                - `AGENTS.md`：本文件。
                - `log.md`：摄取日志（追加写入）。

                ## 2. 摄取流程（4 步 + 一键）

                1. PDF 解析：`PdfParseService` 扫描 `standard/`，按 SHA-256 缓存到 `storage/parsed-cache/`。
                2. 来源页编译：`SourcePageCompileService` 把每份 PDF 编译为 `sources/partN_*.md`。
                3. 主题页生成：`TopicPageGenerateService` 综合各来源页生成 `topics/*.md`。
                4. 索引与规则：`WikiIndexGenerateService` 生成 `INDEX.md`、`AGENTS.md`，追加 `log.md`。

                一键摄取由 `WikiIngestOrchestratorService` 按序执行 1→2→3→4。

                ## 3. 复用机制

                - PDF 解析缓存：`storage/parsed-cache/<sha256>.json`，SHA-256 一致则不重新解析。
                - 来源页复用：frontmatter `source_sha256` 一致则跳过 LLM 编译。
                - 删除 PDF 时，对应缓存与来源页自然失效（SHA-256 不匹配）。

                ## 4. 查询范式（LLM 导航式，无 RAG）

                1. 扫描 `llm-wiki/` 获取全部页面列表（pageId + title + summary + category）。
                2. 第一次 LLM 调用：问题 + 页面标题/摘要列表 → 返回相关 pageId 列表。
                3. 读取选中页面完整 Markdown 正文。
                4. 第二次 LLM 调用：问题 + 选中页面正文 → 返回答案。
                5. 来源追踪 = LLM 选中的 Wiki 页（pageId/title/partNumber）。

                ## 5. LLM 失败处理

                - LLM 调用失败直接抛异常，返回错误信息给前端。
                - 不降级为抽取式硬编码，不返回 null。
                - 前端展示错误信息，用户可重试或检查 LLM 网关配置。

                ## 6. 人工编辑

                - 可直接编辑 `sources/` 与 `topics/` 下的 Markdown 页面。
                - 编辑后需重新执行 Step 4（生成索引）以更新 `INDEX.md`。
                - 不要手工编辑 `INDEX.md` 与 `log.md`，它们由系统自动维护。
                """;
        Path agentsPath = wikiDir.resolve(AGENTS_FILE);
        writeFile(agentsPath, content);
        log.info("生成 AGENTS.md: path={}", agentsPath);
    }

    /**
     * 追加 log.md：本次摄取日志。
     */
    private void appendLogMd(Path wikiDir, List<StandardDocument> documents,
                              List<WikiPage> sourcePages, List<WikiPage> topicPages) {
        Path logPath = wikiDir.resolve(LOG_FILE);
        StringBuilder sb = new StringBuilder();

        // 文件不存在时创建头部。
        if (!Files.exists(logPath)) {
            sb.append("---\n");
            sb.append("title: \"Wiki 摄取日志\"\n");
            sb.append("summary: \"每次摄取操作的记录，便于排查问题\"\n");
            sb.append("category: \"log\"\n");
            sb.append("---\n\n");
            sb.append("# 摄取日志\n\n");
        }

        sb.append("## ").append(Instant.now()).append("\n\n");
        sb.append("| 项 | 值 |\n|---|---|\n");
        sb.append("| 标准文档数 | ").append(documents.size()).append(" |\n");
        sb.append("| 来源页数 | ").append(sourcePages.size()).append(" |\n");
        sb.append("| 主题页数 | ").append(topicPages.size()).append(" |\n");
        sb.append("| 总页数 | ").append(sourcePages.size() + topicPages.size()).append(" |\n\n");

        sb.append("### 标准文档清单\n\n");
        sb.append("| 部分 | 文件名 | SHA-256(前12位) | 页数 |\n|---|---|---|---|\n");
        for (StandardDocument doc : documents) {
            String shaShort = doc.part().sha256() == null ? "-"
                    : doc.part().sha256().substring(0, Math.min(12, doc.part().sha256().length()));
            sb.append("| 第").append(doc.part().partNumber()).append("部分")
                    .append(" | ").append(doc.part().fileName())
                    .append(" | `").append(shaShort).append("`")
                    .append(" | ").append(doc.pages().size()).append(" |\n");
        }
        sb.append("\n");

        appendToFile(logPath, sb.toString());
        log.info("追加 log.md: path={}, documents={}, sourcePages={}, topicPages={}",
                logPath, documents.size(), sourcePages.size(), topicPages.size());
    }

    /**
     * 扫描 Wiki 目录，返回全部页面列表（排除 INDEX/AGENTS/log 元信息文件）。
     *
     * @return 页面信息列表，按 category + partNumber + title 排序。
     */
    public List<WikiPageInfo> listWikiPages() {
        Path wikiDir = properties.getWikiDir().toAbsolutePath().normalize();
        List<WikiPageInfo> pages = new ArrayList<>();
        if (!Files.isDirectory(wikiDir)) {
            return pages;
        }
        try (Stream<Path> walk = Files.walk(wikiDir)) {
            walk.filter(Files::isRegularFile)
                    .filter(p -> p.getFileName().toString().toLowerCase().endsWith(".md"))
                    .filter(p -> !isMetaFile(p.getFileName().toString()))
                    .forEach(p -> {
                        try {
                            pages.add(toPageInfo(p, wikiDir));
                        } catch (Exception ex) {
                            log.warn("读取 Wiki 页面元信息失败，跳过: file={}, error={}",
                                    p, ex.getMessage());
                        }
                    });
        } catch (IOException ex) {
            throw new IllegalStateException("扫描 Wiki 目录失败: " + wikiDir, ex);
        }

        // 排序：sources 在前，topics 在后；同 category 内按 partNumber + title。
        pages.sort(Comparator
                .comparing((WikiPageInfo p) -> categoryOrder(p.category()))
                .thenComparing(p -> p.partNumber() == null ? Integer.MAX_VALUE : p.partNumber())
                .thenComparing(WikiPageInfo::title));
        return pages;
    }

    /**
     * 读取单页详情。
     *
     * @param pageId 页面 ID（相对路径去扩展名，如 sources/part2_检测点）。
     * @return 页面详情；不存在时返回 null。
     */
    public WikiPageDetail readWikiPage(String pageId) {
        if (pageId == null || pageId.isBlank()) {
            return null;
        }
        // 防止路径穿越：归一化后必须仍在 wikiDir 下。
        String safeId = pageId.replace('\\', '/').trim();
        if (safeId.contains("..")) {
            log.warn("拒绝包含 .. 的 pageId: {}", pageId);
            return null;
        }
        Path wikiDir = properties.getWikiDir().toAbsolutePath().normalize();
        Path target = wikiDir.resolve(safeId + ".md").toAbsolutePath().normalize();
        if (!target.startsWith(wikiDir) || !Files.exists(target)) {
            return null;
        }
        try {
            String content = Files.readString(target);
            WikiPageInfo info = toPageInfo(target, wikiDir);
            return new WikiPageDetail(info, content);
        } catch (IOException ex) {
            log.warn("读取 Wiki 页面失败: file={}, error={}", target, ex.getMessage());
            return null;
        }
    }

    /**
     * 统计 Wiki 页面数（排除元信息文件）。
     */
    public int scanWikiPageCount() {
        Path wikiDir = properties.getWikiDir().toAbsolutePath().normalize();
        if (!Files.isDirectory(wikiDir)) {
            return 0;
        }
        try (Stream<Path> walk = Files.walk(wikiDir)) {
            return (int) walk.filter(Files::isRegularFile)
                    .filter(p -> p.getFileName().toString().toLowerCase().endsWith(".md"))
                    .filter(p -> !isMetaFile(p.getFileName().toString()))
                    .count();
        } catch (IOException ex) {
            log.warn("统计 Wiki 页面数失败: dir={}, error={}", wikiDir, ex.getMessage());
            return 0;
        }
    }

    /**
     * 读取 Wiki 页面正文（去 frontmatter），供 LLM 导航式问答使用。
     */
    public String readPageBody(String pageId) {
        WikiPageDetail detail = readWikiPage(pageId);
        if (detail == null) {
            return "";
        }
        return MarkdownUtils.stripFrontMatter(detail.content());
    }

    /**
     * 从文件路径构造 WikiPageInfo。
     */
    private WikiPageInfo toPageInfo(Path file, Path wikiDir) throws IOException {
        String content = Files.readString(file);
        String relativePath = wikiDir.relativize(file).toString().replace('\\', '/');
        String id = relativePath.replaceAll("(?i)\\.md$", "");
        String title = MarkdownUtils.title(content, file.getFileName().toString());
        String summary = MarkdownUtils.summary(content);
        Integer partNumber = MarkdownUtils.partNumber(content);
        String category = deriveCategory(relativePath);
        int sourceCount = countSourceLinks(content);
        Instant lastModified = readLastModified(file);
        return new WikiPageInfo(id, title, category, relativePath, summary,
                sourceCount, partNumber, lastModified);
    }

    /**
     * 根据相对路径推导 category：sources/... → sources，topics/... → topics，其他 → other。
     */
    private String deriveCategory(String relativePath) {
        if (relativePath == null) {
            return "other";
        }
        String normalized = relativePath.replace('\\', '/');
        if (normalized.startsWith("sources/")) {
            return "sources";
        }
        if (normalized.startsWith("topics/")) {
            return "topics";
        }
        return "other";
    }

    /**
     * 统计页面正文中 Markdown 链接到 sources/ 的数量（粗略反映来源引用数）。
     */
    private int countSourceLinks(String content) {
        if (content == null || content.isEmpty()) {
            return 0;
        }
        int count = 0;
        int idx = 0;
        while ((idx = content.indexOf("](sources/", idx)) >= 0) {
            count++;
            idx += 10;
        }
        return count;
    }

    /**
     * 读取文件最后修改时间。
     */
    private Instant readLastModified(Path file) {
        try {
            BasicFileAttributes attrs = Files.readAttributes(file, BasicFileAttributes.class);
            return attrs.lastModifiedTime().toInstant();
        } catch (IOException ex) {
            log.debug("读取最后修改时间失败: file={}, error={}", file, ex.getMessage());
            return null;
        }
    }

    /**
     * 判断是否为元信息文件。
     */
    private boolean isMetaFile(String fileName) {
        return INDEX_FILE.equalsIgnoreCase(fileName)
                || AGENTS_FILE.equalsIgnoreCase(fileName)
                || LOG_FILE.equalsIgnoreCase(fileName);
    }

    /**
     * 分类排序权重：sources=0，topics=1，其他=2。
     */
    private int categoryOrder(String category) {
        if ("sources".equals(category)) {
            return 0;
        }
        if ("topics".equals(category)) {
            return 1;
        }
        return 2;
    }

    /**
     * 从 WikiPage 获取相对文件名（去 sources/ 或 topics/ 前缀）。
     */
    private String relativeFileName(WikiPage page) {
        String relative = page.relativePath().getFileName().toString();
        return relative;
    }

    /**
     * 写文件（覆盖），自动创建父目录。
     */
    private void writeFile(Path path, String content) {
        try {
            Files.createDirectories(path.getParent());
            Files.writeString(path, content == null ? "" : content);
        } catch (IOException ex) {
            throw new IllegalStateException("写入文件失败: " + path, ex);
        }
    }

    /**
     * 追加写文件。
     */
    private void appendToFile(Path path, String content) {
        try {
            Files.createDirectories(path.getParent());
            Files.writeString(path, content == null ? "" : content,
                    java.nio.file.StandardOpenOption.CREATE,
                    java.nio.file.StandardOpenOption.APPEND);
        } catch (IOException ex) {
            throw new IllegalStateException("追加写入文件失败: " + path, ex);
        }
    }
}
