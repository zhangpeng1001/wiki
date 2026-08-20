package com.tudou.agent.wiki.service;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

import com.tudou.agent.wiki.config.QualityWikiProperties;
import com.tudou.agent.wiki.domain.StandardDocument;
import com.tudou.agent.wiki.domain.StandardPart;
import com.tudou.agent.wiki.domain.WikiPage;
import com.tudou.agent.wiki.util.MarkdownUtils;
import com.tudou.agent.wiki.util.TextUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.stereotype.Service;
import org.springframework.util.StopWatch;

/**
 * LLM Wiki 编译器（范式核心）。
 *
 * <p>本服务是 Karpathy「LLM Wiki」范式的核心实现——「摄入时编译」：一次性通读原始 PDF，
 * 调用 LLM 把零散原始资料编译为结构化、互联、可迭代的 Markdown Wiki 页面，写入
 * {@code llm-wiki/} 目录。后续查询阶段只读取已编译的 Wiki 页面，不再重新检索原始片段。</p>
 *
 * <p>三层产出：</p>
 * <ol>
 *   <li>来源页（sources/partN_名称.md）：每份 PDF 编译为一个结构化页面，含 frontmatter 元数据
 *       + 适用范围/数据组织/质量要求等小节 + 原始来源回溯（标注 PDF 页码）。</li>
 *   <li>主题页（topics/*.md）：综合多份 PDF 的跨文档概念（坐标系、质检能力域等），页面间交叉引用。</li>
 *   <li>索引与规则：INDEX.md（页面目录）+ AGENTS.md（维护规则）+ log.md（操作日志）。</li>
 * </ol>
 *
 * <p>降级策略：{@code quality.wiki.llm-generation-enabled=false} 或 LLM 调用失败时，使用
 * {@link TextUtils#extractRequirementLines} 抽取式生成可调试 Markdown，保证无 API Key 也能联调链路。</p>
 */
@Service
public class WikiGeneratorService {

    private static final Logger log = LoggerFactory.getLogger(WikiGeneratorService.class);

    /**
     * 主题页定义：跨文档概念综合。key=文件名，value=主题标题。
     */
    private static final List<TopicSpec> TOPICS = List.of(
            new TopicSpec("空间基准与坐标系", "综合各规范部分中关于空间基准、坐标系、精度要求的规定"),
            new TopicSpec("质检检查项能力域", "综合各规范部分中涉及的质检检查能力与字段规范要求"),
            new TopicSpec("数据组织与字段规范", "综合各规范部分中关于数据分类、字段定义、属性完整性的规定"));

    /**
     * 主题页编译时每个来源页允许带入的最大正文长度（避免主题页 prompt 过长）。
     */
    private static final int TOPIC_PAGE_BODY_LIMIT = 3000;

    private final ChatClient chatClient;
    private final QualityWikiProperties properties;

    public WikiGeneratorService(ChatClient chatClient, QualityWikiProperties properties) {
        this.chatClient = chatClient;
        this.properties = properties;
    }

    /**
     * 编译全部标准 PDF 为 Wiki Markdown 页面，写入 {@code llm-wiki/} 目录。
     *
     * <p>流程：</p>
     * <ol>
     *   <li>清空并重建 llm-wiki/ 目录（保证幂等）。</li>
     *   <li>对每份 PDF 调用 LLM 生成来源页（支持 Java 21 虚拟线程并行）。</li>
     *   <li>综合各来源页生成主题页（交叉引用）。</li>
     *   <li>生成 INDEX.md、AGENTS.md，追加 log.md。</li>
     * </ol>
     *
     * @param documents 已加载的标准 PDF 文档列表（由 StandardDocumentLoader 产出）。
     * @return 生成的全部 Wiki 页面列表（含来源页与主题页，不含 INDEX/AGENTS/log）。
     */
    public List<WikiPage> generate(List<StandardDocument> documents) {
        Path wikiDir = properties.getWikiDir().toAbsolutePath().normalize();
        StopWatch stopWatch = new StopWatch("wiki-generate");
        stopWatch.start();
        int totalPages = documents.stream().mapToInt(doc -> doc.pages().size()).sum();
        boolean parallel = properties.isParallelSourcePageEnabled();
        log.info("开始编译 LLM Wiki: pdfCount={}, totalPages={}, wikiDir={}, llmEnabled={}, parallel={}",
                documents.size(), totalPages, wikiDir, properties.isLlmGenerationEnabled(), parallel);

        // 1. 清空并重建 wiki 目录，保证每次编译结果幂等。
        resetWikiDir(wikiDir);

        List<WikiPage> pages = new ArrayList<>();

        // 2. 编译来源页：每份 PDF 一个页面（支持并行）。
        if (parallel && documents.size() > 1) {
            pages.addAll(generateSourcePagesParallel(documents, wikiDir));
        } else {
            for (StandardDocument doc : documents) {
                try {
                    WikiPage page = generateSourcePage(doc, wikiDir);
                    pages.add(page);
                } catch (Exception ex) {
                    log.error("来源页编译失败，跳过该 PDF: fileName={}, part={}, error={}",
                            doc.part().fileName(), doc.part().partNumber(), ex.getMessage(), ex);
                }
            }
        }
        // 保持来源页按部分编号有序（并行结果顺序不确定）。
        pages.sort(Comparator.comparing(p -> p.partNumber() == null ? Integer.MAX_VALUE : p.partNumber()));

        // 3. 编译主题页：综合跨文档概念，建立交叉引用网络。
        for (TopicSpec topic : TOPICS) {
            try {
                WikiPage page = generateTopicPage(topic, pages, wikiDir);
                pages.add(page);
            } catch (Exception ex) {
                log.warn("主题页编译失败，跳过: topic={}, error={}", topic.title(), ex.getMessage());
            }
        }

        // 4. 生成索引、规则文件，追加操作日志。
        writeIndexPage(pages, wikiDir);
        writeAgentsRules(wikiDir);
        appendLogEntry(documents, pages, wikiDir);

        stopWatch.stop();
        log.info("LLM Wiki 编译完成: sourcePages={}, topicPages={}, total={}, elapsedMs={}",
                documents.size(), TOPICS.size(), pages.size(), stopWatch.getTotalTimeMillis());
        return pages;
    }

    // ------------------------------------------------------------------
    // 并行编译：基于 Java 21 虚拟线程，多份 PDF 同时走 LLM 编译链路
    // ------------------------------------------------------------------

    /**
     * 使用虚拟线程并行编译多份来源页。单个 PDF 失败不影响其他，异常会被捕获并记录。
     *
     * @return 成功生成的 WikiPage 列表（可能少于输入文档数）。
     */
    private List<WikiPage> generateSourcePagesParallel(List<StandardDocument> documents, Path wikiDir) {
        List<WikiPage> result = new ArrayList<>(documents.size());
        // 虚拟线程池：线程数 = PDF 数，IO 密集场景下虚拟线程开销极低。
        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            Map<StandardDocument, Future<WikiPage>> futures = new LinkedHashMap<>();
            AtomicInteger submitted = new AtomicInteger(0);
            for (StandardDocument doc : documents) {
                Future<WikiPage> f = executor.submit(() -> {
                    try {
                        return generateSourcePage(doc, wikiDir);
                    } catch (Exception ex) {
                        log.error("来源页编译失败，跳过该 PDF: fileName={}, part={}, error={}",
                                doc.part().fileName(), doc.part().partNumber(), ex.getMessage(), ex);
                        return null;
                    }
                });
                futures.put(doc, f);
                submitted.incrementAndGet();
            }
            log.info("已提交并行来源页编译任务: count={}", submitted.get());

            // 依次收集结果（每个任务自带超时+重试，此处只取完成结果）。
            for (Map.Entry<StandardDocument, Future<WikiPage>> entry : futures.entrySet()) {
                try {
                    // 单任务上限：(超时秒 + 退避等待) * (重试次数+1) + 额外安全余量
                    long safetyMs = 30_000L;
                    long timeoutSec = (long) properties.getLlmCallTimeoutSeconds() * (properties.getLlmMaxRetries() + 1)
                            + TimeUnit.MILLISECONDS.toSeconds((long) properties.getLlmRetryBackoffMs()
                            * ((1L << Math.max(0, properties.getLlmMaxRetries())) - 1))
                            + TimeUnit.MILLISECONDS.toSeconds(safetyMs);
                    WikiPage page = entry.getValue().get(timeoutSec, TimeUnit.SECONDS);
                    if (page != null) {
                        result.add(page);
                    }
                } catch (TimeoutException ex) {
                    StandardDocument doc = entry.getKey();
                    log.error("并行来源页编译总超时，跳过: fileName={}, part={}, timeoutSec={}",
                            doc.part().fileName(), doc.part().partNumber(), ex.getMessage());
                    entry.getValue().cancel(true);
                } catch (ExecutionException | InterruptedException ex) {
                    StandardDocument doc = entry.getKey();
                    log.error("并行来源页编译异常，跳过: fileName={}, part={}, error={}",
                            doc.part().fileName(), doc.part().partNumber(), ex.getMessage(), ex);
                }
            }
        }
        log.info("并行来源页编译完成: success={}, total={}", result.size(), documents.size());
        return result;
    }

    // ------------------------------------------------------------------
    // 来源页编译
    // ------------------------------------------------------------------

    /**
     * 编译单份 PDF 为来源页 Markdown。
     *
     * @param doc    标准文档（含页级文本）。
     * @param wikiDir wiki 根目录。
     * @return 生成的 WikiPage。
     */
    private WikiPage generateSourcePage(StandardDocument doc, Path wikiDir) {
        StandardPart part = doc.part();
        StopWatch stopWatch = new StopWatch("wiki-source-" + part.slug());
        stopWatch.start();
        String markdown;

        if (properties.isLlmGenerationEnabled()) {
            markdown = generateSourcePageByLlm(doc);
            if (markdown == null || markdown.isBlank()) {
                log.warn("LLM 返回空内容，降级为抽取式: fileName={}", part.fileName());
                markdown = generateSourcePageByExtraction(doc);
            }
        } else {
            log.info("LLM 生成已关闭，使用抽取式: fileName={}", part.fileName());
            markdown = generateSourcePageByExtraction(doc);
        }

        // 确保包含 frontmatter，LLM 偶尔会遗漏。
        markdown = ensureFrontmatter(markdown, part, "sources");

        Path relativePath = Path.of("sources", part.slug() + ".md");
        Path absolutePath = wikiDir.resolve(relativePath);
        writeFile(absolutePath, markdown);

        stopWatch.stop();
        log.info("来源页编译完成: part={}, fileName={}, markdownChars={}, elapsedMs={}",
                part.partNumber(), part.fileName(), markdown.length(), stopWatch.getTotalTimeMillis());
        return toWikiPage(part, relativePath, absolutePath, markdown, "sources");
    }

    /**
     * 调用 LLM 把单份 PDF 全文编译为结构化来源页 Markdown。
     *
     * <p>大文档策略：文本超过 {@code llmChunkSize} 时，以「页」为语义边界切分成多个 chunk，
     * 每个 chunk 分别编译后再调用 LLM 做一次合并；chunk 内部还会把空文本 chunk 提前丢弃，
     * 避免无效 LLM 调用。每个 LLM 调用都自带超时 + 指数退避重试保护。</p>
     */
    private String generateSourcePageByLlm(StandardDocument doc) {
        StandardPart part = doc.part();
        String fullText = doc.fullTextWithPageMarkers();
        int chunkSize = Math.max(1000, properties.getLlmChunkSize());

        if (fullText.length() <= chunkSize) {
            // 小文档：单次编译。
            String prompt = buildSourcePrompt(part, fullText);
            log.debug("调用 LLM 编译来源页(单块): part={}, promptChars={}", part.partNumber(), prompt.length());
            return callLlmWithTimeoutAndRetry("来源页单块 part=" + part.partNumber(), prompt,
                    properties.getLlmCallTimeoutSeconds(), properties.getLlmMaxRetries(),
                    properties.getLlmRetryBackoffMs());
        }

        // —— 大文档：分块 + 逐块编译 + 合并 ——
        List<String> chunks = splitIntoChunksByPage(doc, chunkSize);
        log.info("PDF 文本较大，分块编译: part={}, originalChars={}, chunkCount={}, chunkSize={}",
                part.partNumber(), fullText.length(), chunks.size(), chunkSize);

        List<String> chunkResults = new ArrayList<>(chunks.size());
        for (int i = 0; i < chunks.size(); i++) {
            String chunk = chunks.get(i);
            String chunkPrompt = buildChunkSourcePrompt(part, i + 1, chunks.size(), chunk);
            log.debug("调用 LLM 编译来源页分块: part={}, chunk={}/{}, promptChars={}",
                    part.partNumber(), i + 1, chunks.size(), chunkPrompt.length());
            String result = callLlmWithTimeoutAndRetry(
                    "来源页分块 part=" + part.partNumber() + " chunk=" + (i + 1) + "/" + chunks.size(),
                    chunkPrompt,
                    properties.getLlmCallTimeoutSeconds(),
                    properties.getLlmMaxRetries(),
                    properties.getLlmRetryBackoffMs());
            if (result == null || result.isBlank()) {
                log.warn("来源页分块编译失败，该块将跳过合并: part={}, chunk={}/{}",
                        part.partNumber(), i + 1, chunks.size());
                continue;
            }
            chunkResults.add(result);
        }

        if (chunkResults.isEmpty()) {
            log.error("来源页所有分块均 LLM 调用失败，将降级: part={}", part.partNumber());
            return null;
        }

        // 如果只有 1 块成功，直接返回该块结果，不再二次合并。
        if (chunkResults.size() == 1) {
            log.info("来源页仅 1 块成功，直接使用: part={}, outputChars={}",
                    part.partNumber(), chunkResults.get(0).length());
            return chunkResults.get(0);
        }

        // 多块：调用 LLM 合并为统一的来源页。
        String mergePrompt = buildMergeSourcePrompt(part, chunkResults);
        log.debug("调用 LLM 合并来源页分块: part={}, chunkResults={}, promptChars={}",
                part.partNumber(), chunkResults.size(), mergePrompt.length());
        String merged = callLlmWithTimeoutAndRetry(
                "来源页合并 part=" + part.partNumber(),
                mergePrompt,
                // 合并时允许更大的超时（prompt 更长）
                (int) (properties.getLlmCallTimeoutSeconds() * 1.5),
                properties.getLlmMaxRetries(),
                properties.getLlmRetryBackoffMs());

        if (merged == null || merged.isBlank()) {
            log.warn("来源页合并失败，退化为拼接各分块正文: part={}", part.partNumber());
            return mergeChunkResultsByConcatenation(part, chunkResults);
        }
        log.info("LLM 来源页合并成功: part={}, outputChars={}", part.partNumber(), merged.length());
        return merged;
    }

    /**
     * 以「页」为语义边界切分文档为若干 chunk，避免把同一页内容切成两半。
     *
     * <p>优先保持单页不拆分；若某页本身就超过 chunkSize，则退化为该页内部按字符切分
     * （但仍标注了页码，LLM 可回溯）。空页会被跳过，避免浪费 LLM 调用。</p>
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
            // 当前 chunk 加入该页会超限，先 flush 已有 chunk。
            if (current.length() > 0) {
                chunks.add(current.toString().trim());
                current = new StringBuilder();
            }
            // 单页内容本身超限：在该页内部按字符切分子块。
            if (pageText.length() > chunkSize) {
                int offset = 0;
                while (offset < pageText.length()) {
                    int end = Math.min(offset + chunkSize, pageText.length());
                    String sub = pageText.substring(offset, end);
                    chunks.add(sub.trim());
                    offset = end;
                }
            } else {
                current.append(pageText).append("\n\n");
            }
        }
        if (current.length() > 0) {
            chunks.add(current.toString().trim());
        }
        // 去重+过滤空块。
        return chunks.stream().filter(s -> s != null && !s.isBlank()).toList();
    }

    /**
     * 通用 LLM 调用包装：单线程独立虚拟线程 + 超时 + 指数退避重试。
     *
     * <p>由于 ChatClient 内部阻塞调用不会响应线程中断，这里通过独立虚拟线程+Future#get(timeout)
     * 实现"放弃等待"语义；虽然底层 HTTP 请求仍可能继续运行，但虚拟线程开销极低，且
     * 对业务层已表现为"超时失败"，后续会触发重试或降级，不会阻塞主线程。</p>
     *
     * @param taskTag    日志标签，便于排查。
     * @param prompt     用户 prompt。
     * @param timeoutSec 单次调用超时（秒）。
     * @param maxRetries 最大重试次数（0 表示只尝试 1 次，不重试）。
     * @param backoffMs  重试退避基础毫秒（指数退避）。
     * @return LLM 返回内容；全部失败时返回 null（调用方负责降级）。
     */
    private String callLlmWithTimeoutAndRetry(String taskTag, String prompt,
                                              int timeoutSec, int maxRetries, long backoffMs) {
        int attempts = maxRetries + 1;
        Exception lastEx = null;
        for (int attempt = 1; attempt <= attempts; attempt++) {
            StopWatch sw = new StopWatch(taskTag + "-attempt-" + attempt);
            sw.start();
            try (ExecutorService exec = Executors.newVirtualThreadPerTaskExecutor()) {
                Future<String> future = exec.submit(() -> chatClient.prompt().user(prompt).call().content());
                String content = future.get(timeoutSec, TimeUnit.SECONDS);
                sw.stop();
                if (content == null || content.isBlank()) {
                    lastEx = new IllegalStateException("LLM returned blank content");
                    // 合并失败日志与重试计划为单条 WARN，减少日志行数（建议5）
                    if (attempt < attempts) {
                        long sleepMs = backoffMs * (1L << (attempt - 1));
                        log.warn("LLM 返回空内容，将重试: task={}, attempt={}/{}, elapsedMs={}, nextRetryMs={}",
                                taskTag, attempt, attempts, sw.getTotalTimeMillis(), sleepMs);
                    } else {
                        log.warn("LLM 返回空内容（无重试）: task={}, attempt={}/{}, elapsedMs={}",
                                taskTag, attempt, attempts, sw.getTotalTimeMillis());
                    }
                } else {
                    log.debug("LLM 调用成功: task={}, attempt={}/{}, outputChars={}, elapsedMs={}",
                            taskTag, attempt, attempts, content.length(), sw.getTotalTimeMillis());
                    return content;
                }
            } catch (TimeoutException ex) {
                sw.stop();
                lastEx = ex;
                // 打印完整异常而非 getMessage()（TimeoutException.getMessage() 常为 null）（建议1）
                if (attempt < attempts) {
                    long sleepMs = backoffMs * (1L << (attempt - 1));
                    log.warn("LLM 调用超时，将重试: task={}, attempt={}/{}, timeoutSec={}, elapsedMs={}, nextRetryMs={}",
                            taskTag, attempt, attempts, timeoutSec, sw.getTotalTimeMillis(), sleepMs, ex);
                } else {
                    log.warn("LLM 调用超时（无重试）: task={}, attempt={}/{}, timeoutSec={}, elapsedMs={}",
                            taskTag, attempt, attempts, timeoutSec, sw.getTotalTimeMillis(), ex);
                }
            } catch (ExecutionException | InterruptedException ex) {
                sw.stop();
                lastEx = ex;
                // 打印 cause 而非 getMessage()（ExecutionException.getMessage() 常为 null）（建议1）
                String causeStr = ex.getCause() != null ? ex.getCause().getClass().getName() + ": " + ex.getCause().getMessage()
                        : ex.getClass().getName() + ": " + ex.getMessage();
                if (attempt < attempts) {
                    long sleepMs = backoffMs * (1L << (attempt - 1));
                    log.warn("LLM 调用异常，将重试: task={}, attempt={}/{}, elapsedMs={}, cause={}, nextRetryMs={}",
                            taskTag, attempt, attempts, sw.getTotalTimeMillis(), causeStr, sleepMs, ex);
                } else {
                    log.warn("LLM 调用异常（无重试）: task={}, attempt={}/{}, elapsedMs={}, cause={}",
                            taskTag, attempt, attempts, sw.getTotalTimeMillis(), causeStr, ex);
                }
            }
            // 非最后一次尝试，指数退避后重试。
            if (attempt < attempts) {
                long sleepMs = backoffMs * (1L << (attempt - 1));
                try {
                    Thread.sleep(sleepMs);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }
        // 打印完整异常链而非 getMessage()（建议1）
        String lastErrorStr = lastEx == null ? "none"
                : (lastEx.getCause() != null
                        ? lastEx.getCause().getClass().getName() + ": " + lastEx.getCause().getMessage()
                        : lastEx.getClass().getName() + ": " + lastEx.getMessage());
        log.error("LLM 调用全部失败，将降级: task={}, attempts={}, lastError={}",
                taskTag, attempts, lastErrorStr, lastEx);
        return null;
    }

    /**
     * 大文档分块 prompt：告诉 LLM 只处理当前分块，并在正文中保留页码以便后续合并。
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
     * 大文档合并 prompt：把各 chunk 的 Markdown 结果综合为统一的单页来源页。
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
                2. 正文结构与来源页一致：
                   - # 标题
                   - ## 适用范围
                   - ## 数据组织
                   - ## 字段与属性规范
                   - ## 质量要求
                   - ## 原始来源（综合各分块的页码回溯，去重、按页码排序）
                3. 合并时去重（不同分块可能重复出现相同的"通用要求"），保留最具体、最完整的表述。
                4. 各小节中如内容较多，可在段落内使用"（见第X页）"内联标注来源页码，无需逐条列出。
                5. 最终输出必须表现为单份完整文档，不得在正文中保留"分块 1/分块 2"等中间痕迹。

                ## 各分块编译结果
                %s
                """.formatted(part.partNumber(), part.partName(),
                part.partNumber(), part.partName(),
                part.partNumber(), part.fileName(), part.sha256(),
                chunksSb);
    }

    /**
     * LLM 合并失败的兜底：直接拼接各分块正文（去 frontmatter），保留可检索的降级结果。
     */
    private String mergeChunkResultsByConcatenation(StandardPart part, List<String> chunkResults) {
        StringBuilder builder = new StringBuilder();
        builder.append("---\n");
        builder.append("title: 第").append(part.partNumber()).append("部分 ").append(part.partName()).append("\n");
        builder.append("summary: \"").append(part.partName()).append("（分块编译后拼接合并，建议人工校对）\"\n");
        builder.append("part_number: ").append(part.partNumber()).append("\n");
        builder.append("source_file: ").append(MarkdownUtils.yamlString(part.fileName())).append("\n");
        builder.append("source_sha256: ").append(MarkdownUtils.yamlString(part.sha256())).append("\n");
        builder.append("category: \"sources\"\n");
        builder.append("---\n\n");
        builder.append("# 第").append(part.partNumber()).append("部分 ").append(part.partName()).append("\n\n");
        builder.append("> 本页由分块编译后拼接合并生成，LLM 统一合并步骤失败，内容可能存在重复或结构不统一。\n\n");
        for (int i = 0; i < chunkResults.size(); i++) {
            String body = MarkdownUtils.stripFrontMatter(chunkResults.get(i));
            builder.append("## 分块 ").append(i + 1).append(" 内容\n\n").append(body).append("\n\n");
        }
        return builder.toString();
    }

    /**
     * 构建来源页编译 prompt。明确指定 frontmatter 字段与正文结构，保证输出一致可解析。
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
     * 抽取式降级：不调用 LLM，直接从 PDF 文本中抽取规范性句子拼装为 Markdown。
     *
     * <p>生成的页面虽不如 LLM 综合自然，但足以支撑检索、调试和后续人工校对。
     * 保证无 API Key 时链路仍可用。</p>
     */
    private String generateSourcePageByExtraction(StandardDocument doc) {
        StandardPart part = doc.part();
        List<String> requirements = TextUtils.extractRequirementLines(doc.fullText(), 60);
        log.info("抽取式来源页: part={}, extractedLines={}", part.partNumber(), requirements.size());

        StringBuilder builder = new StringBuilder();
        builder.append("---\n");
        builder.append("title: 第").append(part.partNumber()).append("部分 ").append(part.partName()).append("\n");
        builder.append("summary: \"").append(part.partName()).append("规范要求摘要（抽取式生成）\"\n");
        builder.append("part_number: ").append(part.partNumber()).append("\n");
        builder.append("source_file: ").append(MarkdownUtils.yamlString(part.fileName())).append("\n");
        builder.append("source_sha256: ").append(MarkdownUtils.yamlString(part.sha256())).append("\n");
        builder.append("category: \"sources\"\n");
        builder.append("---\n\n");
        builder.append("# 第").append(part.partNumber()).append("部分 ").append(part.partName()).append("\n\n");
        builder.append("> 本页面由抽取式降级策略生成，未经 LLM 综合，建议后续人工校对。\n\n");
        builder.append("## 规范性要求摘要\n\n");
        if (requirements.isEmpty()) {
            builder.append("（未抽取到明显规范性条款，请检查原始 PDF 文本质量）\n");
        } else {
            for (String line : requirements) {
                builder.append("- ").append(line).append("\n");
            }
        }
        builder.append("\n## 原始来源\n\n");
        builder.append("- 来源文件：").append(part.fileName()).append("\n");
        builder.append("- 页数：").append(doc.pages().size()).append("\n");
        return builder.toString();
    }

    // ------------------------------------------------------------------
    // 主题页编译（跨文档概念综合，建立交叉引用）
    // ------------------------------------------------------------------

    /**
     * 编译跨文档主题页：综合多份来源页中的相关概念，建立交叉引用网络。
     */
    private WikiPage generateTopicPage(TopicSpec topic, List<WikiPage> sourcePages, Path wikiDir) {
        StopWatch stopWatch = new StopWatch("wiki-topic-" + topic.fileName());
        stopWatch.start();

        String slug = topic.fileName().replaceAll("[\\\\/:*?\"<>|\\s]+", "_");
        String markdown;

        if (properties.isLlmGenerationEnabled()) {
            markdown = generateTopicPageByLlm(topic, sourcePages);
            if (markdown == null || markdown.isBlank()) {
                markdown = generateTopicPageByExtraction(topic, sourcePages);
            }
        } else {
            markdown = generateTopicPageByExtraction(topic, sourcePages);
        }

        markdown = ensureTopicFrontmatter(markdown, topic, slug);
        Path relativePath = Path.of("topics", slug + ".md");
        Path absolutePath = wikiDir.resolve(relativePath);
        writeFile(absolutePath, markdown);

        stopWatch.stop();
        log.info("主题页编译完成: topic={}, markdownChars={}, elapsedMs={}",
                topic.title(), markdown.length(), stopWatch.getTotalTimeMillis());
        return new WikiPage("topics/" + slug, topic.title(), "topics",
                relativePath, absolutePath, markdown, null, null);
    }

    /**
     * 调用 LLM 综合各来源页内容生成主题页。
     */
    private String generateTopicPageByLlm(TopicSpec topic, List<WikiPage> sourcePages) {
        // 收集各来源页正文（去 frontmatter），拼接为主题页的输入素材。
        StringBuilder sourcesText = new StringBuilder();
        for (WikiPage page : sourcePages) {
            String body = MarkdownUtils.stripFrontMatter(page.content());
            if (body.length() > TOPIC_PAGE_BODY_LIMIT) {
                body = body.substring(0, TOPIC_PAGE_BODY_LIMIT);
            }
            sourcesText.append("### ").append(page.title()).append("\n")
                    .append(body).append("\n\n");
        }

        String prompt = """
                你是实景三维质检规范知识库的编译器。请把下方「各部分来源页摘要」综合为一份跨文档主题页。

                ## 编译要求
                1. 输出 Markdown，第一段为 YAML frontmatter：
                   - title: "%s"
                   - summary: 1-2 句主题摘要
                   - category: "topics"
                2. 正文结构：
                   - # 标题
                   - ## 概述：该主题的核心要点
                   - ## 跨部分规定：综合各部分中与该主题相关的规定，标注来源（如"见第2部分 检测点"）
                   - ## 相关页面：用 Markdown 链接列出相关来源页（如 [第2部分 检测点](../sources/part2_检测点.md)）
                3. 必须基于素材综合，不得编造；素材不足时可写"暂无相关详细规定"。

                ## 主题
                %s
                说明：%s

                ## 各部分来源页摘要
                %s
                """.formatted(topic.title(), topic.title(), topic.description(), sourcesText);

        log.debug("调用 LLM 编译主题页: topic={}, promptChars={}", topic.title(), prompt.length());
        // 主题页通常 prompt 更长，超时放宽 1.5 倍。
        String content = callLlmWithTimeoutAndRetry(
                "主题页 " + topic.title(),
                prompt,
                (int) (properties.getLlmCallTimeoutSeconds() * 1.5),
                properties.getLlmMaxRetries(),
                properties.getLlmRetryBackoffMs());
        if (content != null) {
            log.info("LLM 主题页生成成功: topic={}, outputChars={}", topic.title(), content.length());
        }
        return content;
    }

    /**
     * 抽取式降级主题页：仅列出相关来源页链接，不做内容综合。
     */
    private String generateTopicPageByExtraction(TopicSpec topic, List<WikiPage> sourcePages) {
        String slug = topic.fileName().replaceAll("[\\\\/:*?\"<>|\\s]+", "_");
        StringBuilder builder = new StringBuilder();
        builder.append("---\n");
        builder.append("title: ").append(MarkdownUtils.yamlString(topic.title())).append("\n");
        builder.append("summary: \"").append(topic.description()).append("（抽取式生成）\"\n");
        builder.append("category: \"topics\"\n");
        builder.append("---\n\n");
        builder.append("# ").append(topic.title()).append("\n\n");
        builder.append("> 本页面由抽取式降级策略生成，仅列出相关来源页，未经 LLM 内容综合。\n\n");
        builder.append("## 相关页面\n\n");
        for (WikiPage page : sourcePages) {
            Path link = Path.of("..", "sources").resolve(page.relativePath().getFileName());
            builder.append("- [").append(page.title()).append("](")
                    .append(link.toString().replace('\\', '/')).append(")\n");
        }
        return builder.toString();
    }

    // ------------------------------------------------------------------
    // 索引页、规则文件、日志
    // ------------------------------------------------------------------

    /**
     * 生成 INDEX.md：全局页面目录与分类导航，便于人工浏览和 LLM 自检。
     */
    private void writeIndexPage(List<WikiPage> pages, Path wikiDir) {
        Map<String, List<WikiPage>> byCategory = new LinkedHashMap<>();
        byCategory.put("sources", new ArrayList<>());
        byCategory.put("topics", new ArrayList<>());
        for (WikiPage page : pages) {
            byCategory.computeIfAbsent(page.category(), k -> new ArrayList<>()).add(page);
        }

        StringBuilder builder = new StringBuilder();
        builder.append("# 质检规范 LLM Wiki 索引\n\n");
        builder.append("> 本 Wiki 由 LLM 从原始 PDF 规范编译生成。请勿直接修改原始 PDF，Wiki 页面可人工编辑。\n\n");
        builder.append("- 生成时间：").append(Instant.now()).append("\n");
        builder.append("- 知识库标识：").append(properties.getKnowledgeBaseId()).append("\n\n");

        builder.append("## 来源页（按规范部分组织）\n\n");
        for (WikiPage page : byCategory.get("sources")) {
            builder.append("- [").append(page.title()).append("](")
                    .append(page.relativePath().toString().replace('\\', '/')).append(")\n");
        }

        builder.append("\n## 主题页（跨文档概念综合）\n\n");
        for (WikiPage page : byCategory.get("topics")) {
            builder.append("- [").append(page.title()).append("](")
                    .append(page.relativePath().toString().replace('\\', '/')).append(")\n");
        }

        writeFile(wikiDir.resolve("INDEX.md"), builder.toString());
        log.info("INDEX.md 已生成: pageCount={}", pages.size());
    }

    /**
     * 生成 AGENTS.md：LLM Wiki 第三层规则文件，定义 Wiki 维护约束。
     *
     * <p>该文件约束 LLM 后续编译/更新行为，也可供人工参考编辑。</p>
     */
    private void writeAgentsRules(Path wikiDir) {
        String content = """
                # AGENTS.md — 质检规范 LLM Wiki 维护规则

                本文件是 LLM Wiki 的第三层（规则层），定义 Wiki 的结构规范与维护约束。

                ## 目录结构
                - `sources/`：来源页，按规范部分组织（partN_名称.md），每页对应一份原始 PDF。
                - `topics/`：主题页，综合跨文档概念，含交叉链接。
                - `INDEX.md`：全局索引与分类导航。
                - `log.md`：摄取/重建操作日志。
                - `AGENTS.md`：本文件。

                ## frontmatter 字段规范
                来源页必须包含：title、summary、part_number、source_file、source_sha256、category。
                主题页必须包含：title、summary、category。

                ## 更新规则
                1. 新增 PDF 时：生成对应来源页，并更新相关主题页的交叉引用与 INDEX.md。
                2. PDF 内容变化（SHA-256 不同）时：重新编译对应来源页，检查并更新引用该页的主题页。
                3. 编译时若新旧条款冲突，以新版为准，并在主题页中标注冲突历史。

                ## 交叉链接约定
                - 主题页引用来源页使用相对路径：`[第2部分 检测点](../sources/part2_检测点.md)`
                - 来源页可引用相关主题页，形成双向链接网络。

                ## 质量约束
                - 内容必须基于原始 PDF，不得编造。
                - 来源页必须可回溯到原始 PDF 页码。
                - 保持简洁客观，便于检索与问答。
                """;
        writeFile(wikiDir.resolve("AGENTS.md"), content);
        log.info("AGENTS.md 已生成");
    }

    /**
     * 追加 log.md：记录本次摄取/重建操作。
     */
    private void appendLogEntry(List<StandardDocument> documents, List<WikiPage> pages, Path wikiDir) {
        Path logPath = wikiDir.resolve("log.md");
        StringBuilder entry = new StringBuilder();
        entry.append("\n## ").append(DateTimeFormatter.ISO_INSTANT.format(Instant.now())).append("\n\n");
        entry.append("- 操作类型：LLM Wiki 编译\n");
        entry.append("- PDF 数量：").append(documents.size()).append("\n");
        entry.append("- Wiki 页面数：").append(pages.size()).append("\n");
        entry.append("- LLM 生成：").append(properties.isLlmGenerationEnabled() ? "启用" : "关闭（抽取式）").append("\n");
        entry.append("- 来源页：\n");
        for (StandardDocument doc : documents) {
            entry.append("  - 第").append(doc.part().partNumber()).append("部分 ")
                    .append(doc.part().partName()).append("（")
                    .append(doc.part().fileName()).append("）\n");
        }
        entry.append("\n");

        try {
            if (Files.exists(logPath)) {
                Files.writeString(logPath, entry.toString(), StandardOpenOption.APPEND);
            } else {
                Files.writeString(logPath, "# LLM Wiki 操作日志\n" + entry);
            }
        } catch (IOException ex) {
            log.warn("追加 log.md 失败: path={}, error={}", logPath, ex.getMessage());
        }
    }

    // ------------------------------------------------------------------
    // 工具方法
    // ------------------------------------------------------------------

    /**
     * 清空并重建 wiki 目录。
     */
    private void resetWikiDir(Path wikiDir) {
        try {
            if (Files.exists(wikiDir)) {
                try (Stream<Path> walk = Files.walk(wikiDir)) {
                    walk.sorted(Comparator.reverseOrder())
                            .filter(path -> !path.equals(wikiDir))
                            .forEach(p -> {
                                try {
                                    Files.deleteIfExists(p);
                                } catch (IOException ex) {
                                    log.warn("删除旧 Wiki 文件失败: path={}, error={}", p, ex.getMessage());
                                }
                            });
                }
                log.info("已清空旧 Wiki 目录: {}", wikiDir);
            }
            Files.createDirectories(wikiDir.resolve("sources"));
            Files.createDirectories(wikiDir.resolve("topics"));
        } catch (IOException ex) {
            throw new IllegalStateException("重建 Wiki 目录失败: " + wikiDir, ex);
        }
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
        // 缺 frontmatter 时补一个最小版本。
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
     * 确保主题页包含合法 frontmatter。
     */
    private String ensureTopicFrontmatter(String markdown, TopicSpec topic, String slug) {
        if (markdown == null) {
            markdown = "";
        }
        if (markdown.startsWith("---")) {
            return markdown;
        }
        return "---\n"
                + "title: " + MarkdownUtils.yamlString(topic.title()) + "\n"
                + "summary: \"" + topic.description() + "\"\n"
                + "category: \"topics\"\n"
                + "---\n\n" + markdown;
    }

    /**
     * 写文件，自动创建父目录。
     */
    private void writeFile(Path path, String content) {
        try {
            Files.createDirectories(path.getParent());
            Files.writeString(path, content == null ? "" : content);
            log.debug("写入 Wiki 文件: path={}, chars={}", path, content == null ? 0 : content.length());
        } catch (IOException ex) {
            throw new IllegalStateException("写入 Wiki 文件失败: " + path, ex);
        }
    }

    /**
     * 构造 WikiPage 对象。
     */
    private WikiPage toWikiPage(StandardPart part, Path relativePath, Path absolutePath,
                                String content, String category) {
        String title = MarkdownUtils.title(content, "第" + part.partNumber() + "部分 " + part.partName());
        return new WikiPage("sources/" + part.slug(), title, category,
                relativePath, absolutePath, content, part.partNumber(), part.fileName());
    }

    /**
     * 主题页规格定义。
     */
    private record TopicSpec(String title, String description) {
        String fileName() {
            return title;
        }
    }
}
