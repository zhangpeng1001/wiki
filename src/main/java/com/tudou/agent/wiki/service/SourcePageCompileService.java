package com.tudou.agent.wiki.service;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;

import com.tudou.agent.wiki.config.QualityWikiProperties;
import com.tudou.agent.wiki.domain.StandardDocument;
import com.tudou.agent.wiki.domain.StandardPart;
import com.tudou.agent.wiki.domain.WikiPage;
import com.tudou.agent.wiki.util.MarkdownUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.util.StopWatch;

/**
 * 来源页编译服务（Step 2）。
 *
 * <p>把每份 PDF 的解析文本通过 LLM 编译为结构化 Markdown 来源页，写入 llm-wiki/sources/。</p>
 *
 * <p>关键特性：</p>
 * <ul>
 *   <li><b>按文档 SHA-256 复用</b>：若现有来源页 frontmatter 的 source_sha256 与当前 PDF 一致，跳过重新编译。</li>
 *   <li><b>并行编译</b>：支持 Java 21 虚拟线程并行编译多份 PDF。</li>
 *   <li><b>大文档分块</b>：超过 llmChunkSize 时按页切分，逐块编译后 LLM 合并。</li>
 *   <li><b>LLM 失败直接抛异常</b>，不降级为抽取式（用户要求）。</li>
 * </ul>
 */
@Service
public class SourcePageCompileService {

    private static final Logger log = LoggerFactory.getLogger(SourcePageCompileService.class);

    private final QualityWikiProperties properties;
    private final LlmCallService llmCallService;

    public SourcePageCompileService(QualityWikiProperties properties, LlmCallService llmCallService) {
        this.properties = properties;
        this.llmCallService = llmCallService;
    }

    /**
     * 编译全部来源页。
     *
     * @param documents 已解析的标准文档列表。
     * @param rebuild   是否强制重新编译（忽略 SHA-256 复用）。
     * @return 生成的 WikiPage 列表（按部分编号排序）。
     */
    public List<WikiPage> compileAll(List<StandardDocument> documents, boolean rebuild) {
        Path wikiDir = properties.getWikiDir().toAbsolutePath().normalize();
        Path sourcesDir = wikiDir.resolve("sources");
        StopWatch stopWatch = new StopWatch("compile-sources");
        stopWatch.start();
        log.info("开始编译来源页: pdfCount={}, rebuild={}, parallel={}",
                documents.size(), rebuild, properties.isParallelSourcePageEnabled());

        // 确保 sources 目录存在。
        try {
            Files.createDirectories(sourcesDir);
        } catch (IOException ex) {
            throw new IllegalStateException("创建 sources 目录失败: " + sourcesDir, ex);
        }

        List<WikiPage> pages;
        if (properties.isParallelSourcePageEnabled() && documents.size() > 1) {
            pages = compileAllParallel(documents, sourcesDir, rebuild);
        } else {
            pages = new ArrayList<>();
            for (StandardDocument doc : documents) {
                pages.add(compileOne(doc, sourcesDir, rebuild));
            }
        }

        pages.sort(Comparator.comparing(p -> p.partNumber() == null ? Integer.MAX_VALUE : p.partNumber()));

        stopWatch.stop();
        log.info("来源页编译完成: sourcePages={}, elapsedMs={}",
                pages.size(), stopWatch.getTotalTimeMillis());
        return pages;
    }

    /**
     * 并行编译多份来源页（虚拟线程）。
     */
    private List<WikiPage> compileAllParallel(List<StandardDocument> documents, Path sourcesDir, boolean rebuild) {
        List<WikiPage> result = new ArrayList<>(documents.size());
        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            Map<StandardDocument, Future<WikiPage>> futures = new LinkedHashMap<>();
            AtomicInteger submitted = new AtomicInteger(0);
            for (StandardDocument doc : documents) {
                Future<WikiPage> f = executor.submit(() -> {
                    try {
                        return compileOne(doc, sourcesDir, rebuild);
                    } catch (Exception ex) {
                        log.error("来源页编译失败，跳过该 PDF: fileName={}, error={}",
                                doc.part().fileName(), ex.getMessage(), ex);
                        throw ex;
                    }
                });
                futures.put(doc, f);
                submitted.incrementAndGet();
            }
            log.info("已提交并行来源页编译任务: count={}", submitted.get());

            for (Map.Entry<StandardDocument, Future<WikiPage>> entry : futures.entrySet()) {
                try {
                    long safetyMs = 30_000L;
                    long timeoutSec = (long) properties.getLlmCallTimeoutSeconds()
                            * (properties.getLlmMaxRetries() + 1)
                            + TimeUnit.MILLISECONDS.toSeconds((long) properties.getLlmRetryBackoffMs()
                            * ((1L << Math.max(0, properties.getLlmMaxRetries())) - 1))
                            + TimeUnit.MILLISECONDS.toSeconds(safetyMs);
                    WikiPage page = entry.getValue().get(timeoutSec, TimeUnit.SECONDS);
                    if (page != null) {
                        result.add(page);
                    }
                } catch (TimeoutException ex) {
                    StandardDocument doc = entry.getKey();
                    throw new IllegalStateException(
                            "并行来源页编译总超时（不降级）: fileName=" + doc.part().fileName(), ex);
                } catch (ExecutionException ex) {
                    StandardDocument doc = entry.getKey();
                    throw new IllegalStateException(
                            "来源页编译失败（不降级）: fileName=" + doc.part().fileName()
                                    + ", cause=" + (ex.getCause() != null ? ex.getCause().getMessage() : ex.getMessage()),
                            ex);
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("并行来源页编译被中断", ex);
                }
            }
        }
        return result;
    }

    /**
     * 编译单份 PDF 为来源页。
     *
     * <p>复用判断：非 rebuild 模式下，若现有 sources/&lt;slug&gt;.md 的 frontmatter source_sha256
     * 与当前 PDF SHA-256 一致，直接读取现有文件跳过 LLM 编译。</p>
     */
    public WikiPage compileOne(StandardDocument doc, Path sourcesDir, boolean rebuild) {
        StandardPart part = doc.part();
        StopWatch stopWatch = new StopWatch("compile-source-" + part.slug());
        stopWatch.start();

        Path relativePath = Path.of("sources", part.slug() + ".md");
        Path absolutePath = properties.getWikiDir().toAbsolutePath().normalize().resolve(relativePath);

        // 复用判断：非 rebuild 时检查现有来源页 SHA-256。
        if (!rebuild && Files.exists(absolutePath)) {
            try {
                String existingContent = Files.readString(absolutePath);
                String existingSha = MarkdownUtils.sourceFile(existingContent);
                // frontmatter 的 source_sha256 字段
                String existingSha256 = extractSourceSha256(existingContent);
                if (part.sha256().equals(existingSha256)) {
                    stopWatch.stop();
                    log.info("来源页 SHA-256 未变化，跳过编译: fileName={}, sha256={}",
                            part.fileName(), part.sha256());
                    return toWikiPage(part, relativePath, absolutePath, existingContent);
                }
            } catch (IOException ex) {
                log.warn("读取现有来源页失败，将重新编译: file={}, error={}",
                        absolutePath, ex.getMessage());
            }
        }

        // LLM 编译。
        String markdown = generateSourcePageByLlm(doc);
        markdown = ensureFrontmatter(markdown, part, "sources");
        writeFile(absolutePath, markdown);

        stopWatch.stop();
        log.info("来源页编译完成: part={}, fileName={}, markdownChars={}, elapsedMs={}",
                part.partNumber(), part.fileName(), markdown.length(), stopWatch.getTotalTimeMillis());
        return toWikiPage(part, relativePath, absolutePath, markdown);
    }

    /**
     * 调用 LLM 把单份 PDF 全文编译为结构化来源页 Markdown。
     *
     * <p>大文档策略：文本超过 llmChunkSize 时按页切分，逐块编译后 LLM 合并。
     * LLM 调用失败直接抛异常（不降级）。</p>
     */
    private String generateSourcePageByLlm(StandardDocument doc) {
        StandardPart part = doc.part();
        String fullText = doc.fullTextWithPageMarkers();
        int chunkSize = Math.max(100000, properties.getLlmChunkSize());

        if (fullText.length() <= chunkSize) {
            // 小文档：单次编译。
            String prompt = buildSourcePrompt(part, fullText);
            log.debug("调用 LLM 编译来源页(单块): part={}, promptChars={}", part.partNumber(), prompt.length());
            return llmCallService.call("来源页单块 part=" + part.partNumber(), prompt);
        }

        // 大文档：分块 + 逐块编译 + 合并。
        List<String> chunks = splitIntoChunksByPage(doc, chunkSize);
        log.info("PDF 文本较大，分块编译: part={}, originalChars={}, chunkCount={}, chunkSize={}",
                part.partNumber(), fullText.length(), chunks.size(), chunkSize);

        List<String> chunkResults = new ArrayList<>(chunks.size());
        for (int i = 0; i < chunks.size(); i++) {
            String chunk = chunks.get(i);
            String chunkPrompt = buildChunkSourcePrompt(part, i + 1, chunks.size(), chunk);
            log.debug("调用 LLM 编译来源页分块: part={}, chunk={}/{}", part.partNumber(), i + 1, chunks.size());
            String result = llmCallService.call(
                    "来源页分块 part=" + part.partNumber() + " chunk=" + (i + 1) + "/" + chunks.size(),
                    chunkPrompt);
            chunkResults.add(result);
        }

        if (chunkResults.size() == 1) {
            return chunkResults.get(0);
        }

        // 多块：调用 LLM 合并。
        String mergePrompt = buildMergeSourcePrompt(part, chunkResults);
        log.debug("调用 LLM 合并来源页分块: part={}, chunkResults={}", part.partNumber(), chunkResults.size());
        return llmCallService.callWithTimeout(
                "来源页合并 part=" + part.partNumber(),
                mergePrompt,
                (int) (properties.getLlmCallTimeoutSeconds() * 1.5));
    }

    /**
     * 以「页」为语义边界切分文档为若干 chunk。
     */
    private List<String> splitIntoChunksByPage(StandardDocument doc, int chunkSize) {
        List<String> chunks = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        for (var page : doc.pages()) {
            String pageText = "【第" + page.pageNumber() + "页】\n" + page.text();
            if (current.length() + pageText.length() <= chunkSize) {
                current.append(pageText).append("\n\n");
                continue;
            }
            if (current.length() > 0) {
                chunks.add(current.toString().trim());
                current = new StringBuilder();
            }
            if (pageText.length() > chunkSize) {
                int offset = 0;
                while (offset < pageText.length()) {
                    int end = Math.min(offset + chunkSize, pageText.length());
                    chunks.add(pageText.substring(offset, end).trim());
                    offset = end;
                }
            } else {
                current.append(pageText).append("\n\n");
            }
        }
        if (current.length() > 0) {
            chunks.add(current.toString().trim());
        }
        return chunks.stream().filter(s -> s != null && !s.isBlank()).toList();
    }

    /**
     * 单块来源页编译 prompt。
     */
    private String buildSourcePrompt(StandardPart part, String pdfText) {
        return """
                你是实景三维质检规范知识库的编译器。请把下方「原始规范文本」编译为一份结构化的 Markdown Wiki 页面。

                ## 编译要求
                1. 输出必须是合法 Markdown，第一段为 YAML frontmatter（--- 包裹），字段如下：
                   - title: 页面标题（如"第%d部分 %s"）
                   - summary: 1-2 句摘要
                   - part_number: %d
                   - source_file: "%s"
                   - source_sha256: "%s"
                   - category: "sources"
                2. frontmatter 后是正文，使用一级标题与二级/三级标题组织：
                   - # 标题
                   - ## 适用范围：该部分规范的适用对象与场景
                   - ## 数据组织：数据分类、图层结构、要素类型等
                   - ## 字段与属性规范：字段名、类型、长度、必填、值域等
                   - ## 质量要求：几何质量、属性质量、精度要求、坐标精度等
                   - ## 原始来源：列出关键条款对应的原始 PDF 页码（格式：第X页：条款摘要）
                3. 内容必须基于「原始规范文本」，不得编造；信息不足的小节可写"本部分未涉及"。
                4. 保持简洁客观，便于后续检索与问答。

                ## 原始规范文本（第%d部分 %s）
                %s
                """.formatted(part.partNumber(), part.partName(), part.partNumber(),
                part.fileName(), part.sha256(), part.partNumber(), part.partName(), pdfText);
    }

    /**
     * 分块编译 prompt。
     */
    private String buildChunkSourcePrompt(StandardPart part, int chunkIndex, int totalChunks, String chunkText) {
        return """
                你是实景三维质检规范知识库的编译器。当前正在编译一份规范的第 %d/%d 分块（完整文档较长，已按 PDF 页切分）。

                ## 编译要求
                1. 输出必须是合法 Markdown，第一段为 YAML frontmatter（--- 包裹），字段如下：
                   - title: "第%d部分 %s（分块 %d/%d）"
                   - summary: 本分块内容的 1-2 句摘要
                   - part_number: %d
                   - source_file: "%s"
                   - source_sha256: "%s"
                   - category: "sources"
                   - chunk_index: %d
                   - chunk_total: %d
                2. frontmatter 后是正文，使用二级/三级标题组织内容：
                   - ## 本分块范围：说明本分块覆盖的 PDF 页码范围与内容主题
                   - ## 数据组织与字段：本分块涉及的数据分类、图层、字段定义等
                   - ## 质量要求与检查项：本分块涉及的几何/属性/精度要求等
                   - ## 原始来源回溯：列出关键条款对应的原始 PDF 页码（格式：第X页：条款摘要）
                3. 内容必须严格基于下方「本分块原始文本」，不得编造；信息不足的小节写"本分块未涉及"。
                4. 保持简洁客观，后续还会有合并步骤统一整合全文档内容。

                ## 本分块原始文本
                %s
                """.formatted(chunkIndex, totalChunks,
                part.partNumber(), part.partName(), chunkIndex, totalChunks,
                part.partNumber(), part.fileName(), part.sha256(),
                chunkIndex, totalChunks, chunkText);
    }

    /**
     * 合并 prompt。
     */
    private String buildMergeSourcePrompt(StandardPart part, List<String> chunkResults) {
        StringBuilder chunksSb = new StringBuilder();
        for (int i = 0; i < chunkResults.size(); i++) {
            chunksSb.append("### 分块 ").append(i + 1).append(" 编译结果\n")
                    .append(chunkResults.get(i)).append("\n\n");
        }
        return """
                你是实景三维质检规范知识库的编译器。下方是同一份规范文档（第%d部分 %s）按 PDF 页分块后、
                各块独立编译得到的 Markdown 结果。请把它们合并为一份统一、去重、结构化的 Wiki 来源页。

                ## 合并要求
                1. 输出第一段为 YAML frontmatter：
                   - title: "第%d部分 %s"
                   - summary: 1-2 句全文摘要（综合所有分块）
                   - part_number: %d
                   - source_file: "%s"
                   - source_sha256: "%s"
                   - category: "sources"
                2. 正文结构：
                   - # 标题
                   - ## 适用范围
                   - ## 数据组织
                   - ## 字段与属性规范
                   - ## 质量要求
                   - ## 原始来源（综合各分块的页码回溯，去重、按页码排序）
                3. 合并时去重，保留最具体、最完整的表述。
                4. 最终输出必须表现为单份完整文档，不得保留"分块 1/分块 2"等中间痕迹。

                ## 各分块编译结果
                %s
                """.formatted(part.partNumber(), part.partName(),
                part.partNumber(), part.partName(),
                part.partNumber(), part.fileName(), part.sha256(),
                chunksSb);
    }

    /**
     * 从 frontmatter 提取 source_sha256 字段。
     */
    private String extractSourceSha256(String markdown) {
        if (markdown == null) {
            return null;
        }
        java.util.regex.Matcher matcher = java.util.regex.Pattern
                .compile("(?m)^source_sha256:\\s*[\"']?(.+?)[\"']?\\s*$")
                .matcher(markdown);
        return matcher.find() ? matcher.group(1).trim() : null;
    }

    /**
     * 确保来源页包含合法 frontmatter；LLM 偶尔遗漏时补齐。
     */
    private String ensureFrontmatter(String markdown, StandardPart part, String category) {
        if (markdown == null) {
            markdown = "";
        }
        if (markdown.startsWith("---")) {
            return markdown;
        }
        StringBuilder header = new StringBuilder();
        header.append("---\n");
        header.append("title: 第").append(part.partNumber()).append("部分 ").append(part.partName()).append("\n");
        header.append("summary: \"").append(part.partName()).append("规范编译页\"\n");
        header.append("part_number: ").append(part.partNumber()).append("\n");
        header.append("source_file: ").append(MarkdownUtils.yamlString(part.fileName())).append("\n");
        header.append("source_sha256: ").append(MarkdownUtils.yamlString(part.sha256())).append("\n");
        header.append("category: \"").append(category).append("\"\n");
        header.append("---\n\n");
        return header + markdown;
    }

    /**
     * 写文件，自动创建父目录。
     */
    private void writeFile(Path path, String content) {
        try {
            Files.createDirectories(path.getParent());
            Files.writeString(path, content == null ? "" : content);
            log.debug("写入来源页: path={}, chars={}", path, content == null ? 0 : content.length());
        } catch (IOException ex) {
            throw new IllegalStateException("写入来源页失败: " + path, ex);
        }
    }

    /**
     * 构造 WikiPage 对象。
     */
    private WikiPage toWikiPage(StandardPart part, Path relativePath, Path absolutePath, String content) {
        String title = MarkdownUtils.title(content, "第" + part.partNumber() + "部分 " + part.partName());
        return new WikiPage("sources/" + part.slug(), title, "sources",
                relativePath, absolutePath, content, part.partNumber(), part.fileName());
    }
}
