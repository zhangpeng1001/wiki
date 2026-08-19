package com.tudou.agent.wiki.service;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import com.tudou.agent.wiki.config.QualityWikiProperties;
import com.tudou.agent.wiki.config.VectorStoreConfig.MilvusAvailability;
import com.tudou.agent.wiki.util.MarkdownUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Service;
import org.springframework.util.StopWatch;

/**
 * Wiki 索引服务。
 *
 * <p>负责把 LLM 编译产出的 Wiki Markdown 页面切块、嵌入并写入 Milvus 向量库，
 * 并提供基于向量相似度的检索能力（含元数据过滤）。</p>
 *
 * <p>与传统 RAG 的关键区别：本服务索引的是 LLM 已编译的结构化 Wiki 页面（来源页 + 主题页），
 * 而非原始 PDF 片段。因此查询命中的是已综合、已结构化的知识，并通过 metadata 回溯到原始 PDF。</p>
 *
 * <p>每个 chunk 的 metadata 包含：knowledge_base_id、wiki_page_id、title、part_number、
 * source_file、file_name、file_path、category，支撑来源追踪与按部分/文件名过滤检索。</p>
 */
@Service
public class WikiIndexService {

    private static final Logger log = LoggerFactory.getLogger(WikiIndexService.class);

    /**
     * metadata 键名常量，统一管理避免拼写不一致导致过滤失效。
     */
    public static final String META_KNOWLEDGE_BASE_ID = "knowledge_base_id";
    public static final String META_WIKI_PAGE_ID = "wiki_page_id";
    public static final String META_TITLE = "title";
    public static final String META_PART_NUMBER = "part_number";
    public static final String META_SOURCE_FILE = "source_file";
    public static final String META_FILE_NAME = "file_name";
    public static final String META_FILE_PATH = "file_path";
    public static final String META_CATEGORY = "category";

    private final VectorStore vectorStore;
    private final QualityWikiProperties properties;
    private final MilvusAvailability milvusAvailability;

    /**
     * @param vectorStore 使用 {@link Lazy} 注入，配合 {@code milvusLazyInitPostProcessor}
     *                    保证 MilvusClient 在 Spring 启动阶段不会被急切实例化，
     *                    避免 Milvus 不可达时应用启动失败。
     */
    public WikiIndexService(@Lazy VectorStore vectorStore,
                            QualityWikiProperties properties,
                            MilvusAvailability milvusAvailability) {
        this.vectorStore = vectorStore;
        this.properties = properties;
        this.milvusAvailability = milvusAvailability;
    }

    /**
     * 暴露 Milvus 可达性状态（供 HealthController / 上层编排使用）。
     */
    public MilvusAvailability getMilvusAvailability() {
        return milvusAvailability;
    }

    /**
     * 扫描 {@code llm-wiki/} 下全部 Markdown 页面，切块并写入 Milvus。
     *
     * <p>流程：删除旧知识库数据 → 读取 Wiki 页面 → 解析 frontmatter → 构造 Document
     * （含 metadata）→ TokenTextSplitter 切块 → VectorStore.add（自动嵌入写入）。</p>
     *
     * @return 写入 Milvus 的 chunk（Document）总数。Milvus 不可达时返回 -1，
     *         调用方可据此给出友好提示而非直接抛异常。
     */
    public int indexWikiPages() {
        Path wikiDir = properties.getWikiDir().toAbsolutePath().normalize();
        StopWatch stopWatch = new StopWatch("wiki-index");
        stopWatch.start();
        log.info("开始索引 Wiki 页面: wikiDir={}, chunkSize={}, knowledgeBaseId={}",
                wikiDir, properties.getChunkSize(), properties.getKnowledgeBaseId());

        // 0. 前置检查：Milvus 不可达时立即返回，避免后续步骤卡在 gRPC 10s 超时。
        if (!milvusAvailability.isAvailable()) {
            stopWatch.stop();
            log.error("索引 Wiki 页面中止: Milvus 不可达, lastError={}",
                    milvusAvailability.getLastError());
            return -1;
        }

        // 1. 删除该知识库的旧向量数据，避免重复写入（rebuild 场景）。
        deleteOldKnowledge();

        // 2. 扫描 Wiki Markdown 文件（sources/ 与 topics/）。
        List<Path> mdFiles = scanMarkdownFiles(wikiDir);
        if (mdFiles.isEmpty()) {
            log.warn("Wiki 目录下没有 Markdown 文件，索引为空: {}", wikiDir);
            stopWatch.stop();
            return 0;
        }

        // 3. 每个 Wiki 页面转为 Spring AI Document（带 frontmatter metadata）。
        List<Document> documents = new ArrayList<>();
        for (Path mdFile : mdFiles) {
            List<Document> pageDocs = toDocuments(mdFile, wikiDir);
            documents.addAll(pageDocs);
        }
        log.info("Wiki 页面解析完成: fileCount={}, documentCount(切块前)={}", mdFiles.size(), documents.size());

        // 4. 切块：Wiki 页面已是结构化知识，按配置的 chunkSize 切块。
        List<Document> chunks = splitDocuments(documents);

        // 5. 写入向量库（add 时由 EmbeddingModel 自动嵌入）。
        int written = addToVectorStore(chunks);

        stopWatch.stop();
        log.info("Wiki 索引完成: wikiFiles={}, chunks={}, written={}, elapsedMs={}",
                mdFiles.size(), chunks.size(), written, stopWatch.getTotalTimeMillis());
        return written;
    }

    /**
     * 删除当前知识库在向量库中的旧数据。
     *
     * <p>通过 metadata 的 knowledge_base_id 过滤删除，避免影响其他 collection 数据。</p>
     */
    public void deleteOldKnowledge() {
        String filter = META_KNOWLEDGE_BASE_ID + " == '" + properties.getKnowledgeBaseId() + "'";
        try {
            StopWatch sw = new StopWatch("delete-old-knowledge");
            sw.start();
            vectorStore.delete(filter);
            sw.stop();
            log.info("已删除旧知识库向量数据: filter={}, elapsedMs={}", filter, sw.getTotalTimeMillis());
        } catch (Exception ex) {
            // 删除失败不阻断流程：可能是 collection 不存在或为空，继续写入即可。
            log.warn("删除旧向量数据失败（可忽略，继续写入）: filter={}, error={}", filter, ex.getMessage());
        }
    }

    /**
     * 扫描 wiki 目录下的 Markdown 文件（排除 INDEX/log/AGENTS 等非知识页）。
     */
    private List<Path> scanMarkdownFiles(Path wikiDir) {
        List<Path> files = new ArrayList<>();
        try (Stream<Path> walk = Files.walk(wikiDir)) {
            walk.filter(Files::isRegularFile)
                    .filter(p -> p.getFileName().toString().toLowerCase().endsWith(".md"))
                    .filter(p -> !isMetaFile(p.getFileName().toString()))
                    .sorted(Comparator.comparing(p -> p.toString()))
                    .forEach(files::add);
        } catch (IOException ex) {
            throw new IllegalStateException("扫描 Wiki Markdown 文件失败: " + wikiDir, ex);
        }
        return files;
    }

    /**
     * 判断是否为非知识性元文件（索引、日志、规则）。
     */
    private boolean isMetaFile(String fileName) {
        return "INDEX.md".equalsIgnoreCase(fileName)
                || "log.md".equalsIgnoreCase(fileName)
                || "AGENTS.md".equalsIgnoreCase(fileName);
    }

    /**
     * 把单个 Markdown 文件转为 Document 列表（每个 Document 代表该页一整页，后续再切块）。
     *
     * <p>解析 frontmatter 提取 title/part_number/source_file/category，写入 metadata，
     * 支撑来源追踪与过滤检索。正文去除 frontmatter，避免元数据污染嵌入向量。</p>
     */
    private List<Document> toDocuments(Path mdFile, Path wikiDir) {
        String fileName = mdFile.getFileName().toString();
        String content;
        try {
            content = Files.readString(mdFile);
        } catch (IOException ex) {
            log.warn("读取 Wiki 文件失败，跳过: path={}, error={}", mdFile, ex.getMessage());
            return List.of();
        }
        if (content.isBlank()) {
            log.debug("Wiki 文件内容为空，跳过: {}", fileName);
            return List.of();
        }

        // 解析 frontmatter 元数据。
        String title = MarkdownUtils.title(content, fileName.replaceFirst("(?i)\\.md$", ""));
        String summary = MarkdownUtils.summary(content);
        Integer partNumber = MarkdownUtils.partNumber(content);
        String sourceFile = MarkdownUtils.sourceFile(content);
        String category = resolveCategory(mdFile, wikiDir);
        String pageId = resolvePageId(mdFile, wikiDir);
        String relativePath = wikiDir.relativize(mdFile).toString().replace('\\', '/');

        // 文件名用于 retrieve 接口的 file_name 过滤（兼容旧系统）。
        String wikiFileName = fileName;

        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put(META_KNOWLEDGE_BASE_ID, properties.getKnowledgeBaseId());
        metadata.put(META_WIKI_PAGE_ID, pageId);
        metadata.put(META_TITLE, title);
        if (partNumber != null) {
            metadata.put(META_PART_NUMBER, partNumber);
        }
        if (sourceFile != null) {
            metadata.put(META_SOURCE_FILE, sourceFile);
        }
        metadata.put(META_FILE_NAME, wikiFileName);
        metadata.put(META_FILE_PATH, relativePath);
        metadata.put(META_CATEGORY, category);
        metadata.put("summary", summary);

        // 正文去除 frontmatter，避免元数据污染嵌入。
        String body = MarkdownUtils.stripFrontMatter(content);
        Document doc = new Document(body, metadata);
        log.debug("Wiki 页面转 Document: file={}, pageId={}, part={}, category={}, bodyChars={}",
                fileName, pageId, partNumber, category, body.length());
        return List.of(doc);
    }

    /**
     * 根据 Wiki 文件所在子目录判定 category。
     */
    private String resolveCategory(Path mdFile, Path wikiDir) {
        Path relative = wikiDir.relativize(mdFile);
        if (relative.getNameCount() > 1) {
            return relative.getName(0).toString();
        }
        return "root";
    }

    /**
     * 生成页面稳定 ID：相对路径去扩展名。
     */
    private String resolvePageId(Path mdFile, Path wikiDir) {
        Path relative = wikiDir.relativize(mdFile);
        return relative.toString().replace('\\', '/').replaceAll("(?i)\\.md$", "");
    }

    /**
     * 切块：按字符数切分（保留段落边界），metadata 继承到每个 chunk。
     *
     * <p>Wiki 页面已是结构化 Markdown，这里采用字符级切块（按 chunkSize 配置），
     * 在段落/句子边界尽量切分，保留一定重叠避免割裂语义。每个 chunk 继承父 Document 的全部 metadata。</p>
     */
    private List<Document> splitDocuments(List<Document> documents) {
        if (documents.isEmpty()) {
            return List.of();
        }
        StopWatch sw = new StopWatch("chunk-split");
        sw.start();
        int chunkSize = properties.getChunkSize();
        int overlap = Math.max(50, chunkSize / 8);
        List<Document> chunks = new ArrayList<>();
        for (Document doc : documents) {
            chunks.addAll(splitOne(doc, chunkSize, overlap));
        }
        sw.stop();

        int capped = Math.min(chunks.size(), properties.getMaxNumChunks());
        List<Document> result = chunks.size() > properties.getMaxNumChunks()
                ? new ArrayList<>(chunks.subList(0, capped))
                : chunks;
        log.info("Wiki 切块完成: inputPages={}, chunks={}, capped={}, elapsedMs={}",
                documents.size(), chunks.size(), result.size(), sw.getTotalTimeMillis());
        if (chunks.size() > properties.getMaxNumChunks()) {
            log.warn("切块数超出上限已截断: original={}, max={}", chunks.size(), properties.getMaxNumChunks());
        }
        return result;
    }

    /**
     * 把单个 Document 按字符数切分为多个 chunk，每个继承 metadata。
     */
    private List<Document> splitOne(Document doc, int chunkSize, int overlap) {
        String text = doc.getText();
        if (text == null || text.isEmpty()) {
            return List.of();
        }
        if (text.length() <= chunkSize) {
            return List.of(new Document(text, doc.getMetadata()));
        }
        List<Document> parts = new ArrayList<>();
        int start = 0;
        while (start < text.length()) {
            int end = Math.min(start + chunkSize, text.length());
            // 尽量在段落/句号边界切分，避免割裂语义。
            int boundary = findBoundary(text, start, end);
            if (boundary > start) {
                end = boundary;
            }
            String chunkText = text.substring(start, end).trim();
            if (!chunkText.isEmpty()) {
                parts.add(new Document(chunkText, doc.getMetadata()));
            }
            if (end >= text.length()) {
                break;
            }
            start = Math.max(end - overlap, start + 1);
        }
        return parts;
    }

    /**
     * 在 [start, end] 范围内寻找最近的段落/句子边界。
     */
    private int findBoundary(String text, int start, int end) {
        for (int i = end - 1; i > start + end / 2; i--) {
            char c = text.charAt(i);
            if (c == '\n' || c == '。' || c == '；' || c == ';' || c == '。') {
                return i + 1;
            }
        }
        return -1;
    }

    /**
     * 写入向量库，分批避免单次请求过大。
     */
    private int addToVectorStore(List<Document> chunks) {
        if (chunks.isEmpty()) {
            return 0;
        }
        StopWatch sw = new StopWatch("vector-store-add");
        sw.start();
        int batchSize = 50;
        int total = 0;
        for (int i = 0; i < chunks.size(); i += batchSize) {
            int end = Math.min(i + batchSize, chunks.size());
            List<Document> batch = chunks.subList(i, end);
            try {
                vectorStore.add(batch);
                total += batch.size();
                log.debug("向量写入批次完成: batchIndex={}, batchSize={}, cumulative={}",
                        i / batchSize, batch.size(), total);
            } catch (Exception ex) {
                log.error("向量写入批次失败: batchIndex={}, batchSize={}, error={}",
                        i / batchSize, batch.size(), ex.getMessage(), ex);
            }
        }
        sw.stop();
        log.info("向量写入完成: total={}, elapsedMs={}", total, sw.getTotalTimeMillis());
        return total;
    }

    // ------------------------------------------------------------------
    // 检索能力
    // ------------------------------------------------------------------

    /**
     * 向量相似度检索。
     *
     * @param question     检索问题。
     * @param topK         返回条数。
     * @param fileNameFilter 可选的 Wiki 文件名过滤（精确匹配 metadata.file_name）；null 表示不过滤。
     * @return 匹配的 Document 列表（含 score），按相似度从高到低排序。
     */
    public List<Document> similaritySearch(String question, int topK, String fileNameFilter) {
        SearchRequest.Builder builder = SearchRequest.builder()
                .query(question)
                .topK(topK);
        if (fileNameFilter != null && !fileNameFilter.isBlank()) {
            String filter = META_FILE_NAME + " == '" + fileNameFilter + "'";
            builder.filterExpression(filter);
            log.info("启用元数据过滤检索: question={}, topK={}, file_name={}",
                    TextUtils_preview(question), topK, fileNameFilter);
        } else {
            log.info("向量检索: question={}, topK={}", TextUtils_preview(question), topK);
        }

        try {
            List<Document> results = vectorStore.similaritySearch(builder.build());
            logSearchResults(question, results);
            return results;
        } catch (Exception ex) {
            log.error("向量检索失败: question={}, error={}", TextUtils_preview(question), ex.getMessage(), ex);
            return List.of();
        }
    }

    /**
     * 按规范部分编号检索。
     *
     * @param question    检索问题。
     * @param partNumber  规范部分编号（1~7）。
     * @param topK        返回条数。
     * @return 匹配的 Document 列表。
     */
    public List<Document> similaritySearchByPart(String question, int partNumber, int topK) {
        String filter = META_PART_NUMBER + " == " + partNumber;
        log.info("按部分检索: question={}, partNumber={}, topK={}", TextUtils_preview(question), partNumber, topK);
        try {
            List<Document> results = vectorStore.similaritySearch(SearchRequest.builder()
                    .query(question)
                    .topK(topK)
                    .filterExpression(filter)
                    .build());
            logSearchResults(question, results);
            return results;
        } catch (Exception ex) {
            log.error("按部分检索失败: question={}, part={}, error={}",
                    TextUtils_preview(question), partNumber, ex.getMessage(), ex);
            return List.of();
        }
    }

    /**
     * 统计现有 Wiki 页面数（跳过编译时用于结果展示与健康检查）。
     */
    public int scanWikiPageCount() {
        Path wikiDir = properties.getWikiDir().toAbsolutePath().normalize();
        return scanMarkdownFiles(wikiDir).size();
    }

    /**
     * 扫描 Wiki 页面列表，返回展示用的 WikiPageInfo（含 frontmatter 元信息）。
     *
     * @return 按路径排序的页面列表。
     */
    public List<com.tudou.agent.wiki.dto.WikiPageInfo> listWikiPages() {
        Path wikiDir = properties.getWikiDir().toAbsolutePath().normalize();
        List<Path> files = scanMarkdownFiles(wikiDir);
        List<com.tudou.agent.wiki.dto.WikiPageInfo> infos = new ArrayList<>();
        for (Path file : files) {
            try {
                infos.add(toWikiPageInfo(file, wikiDir));
            } catch (Exception ex) {
                log.warn("解析 Wiki 页面信息失败，跳过: file={}, error={}", file, ex.getMessage());
            }
        }
        log.info("列出 Wiki 页面: count={}", infos.size());
        return infos;
    }

    /**
     * 读取指定页面的完整内容与元信息。
     *
     * @param pageId 页面 ID（相对路径去扩展名）。
     * @return 页面详情；不存在时返回 null。
     */
    public com.tudou.agent.wiki.dto.WikiPageDetail readWikiPage(String pageId) {
        Path wikiDir = properties.getWikiDir().toAbsolutePath().normalize();
        Path target = wikiDir.resolve(pageId + ".md").toAbsolutePath().normalize();
        // 防止路径穿越：确保目标在 wiki 目录内。
        if (!target.startsWith(wikiDir) || !Files.exists(target)) {
            log.warn("Wiki 页面不存在或路径越界: pageId={}", pageId);
            return null;
        }
        try {
            String content = Files.readString(target);
            com.tudou.agent.wiki.dto.WikiPageInfo info = toWikiPageInfo(target, wikiDir);
            return new com.tudou.agent.wiki.dto.WikiPageDetail(info, content);
        } catch (IOException ex) {
            throw new IllegalStateException("读取 Wiki 页面失败: " + target, ex);
        }
    }

    /**
     * 把单个 Markdown 文件转为展示用 WikiPageInfo。
     */
    private com.tudou.agent.wiki.dto.WikiPageInfo toWikiPageInfo(Path mdFile, Path wikiDir) throws IOException {
        String content = Files.readString(mdFile);
        String fileName = mdFile.getFileName().toString();
        String title = MarkdownUtils.title(content, fileName.replaceFirst("(?i)\\.md$", ""));
        String summary = MarkdownUtils.summary(content);
        Integer partNumber = MarkdownUtils.partNumber(content);
        String category = resolveCategory(mdFile, wikiDir);
        String pageId = resolvePageId(mdFile, wikiDir);
        String relativePath = wikiDir.relativize(mdFile).toString().replace('\\', '/');
        Instant lastModified;
        try {
            lastModified = Files.getLastModifiedTime(mdFile).toInstant();
        } catch (IOException ex) {
            lastModified = Instant.now();
        }
        // 来源页引用的原始来源数（frontmatter source_file 存在则记 1）。
        int sourceCount = MarkdownUtils.sourceFile(content) != null ? 1 : 0;
        return new com.tudou.agent.wiki.dto.WikiPageInfo(
                pageId, title, category, relativePath, summary, sourceCount, partNumber, lastModified);
    }

    /**
     * 检索全部知识库数据（用于健康检查/统计）。
     */
    public long countKnowledgeDocuments() {
        try {
            List<Document> all = vectorStore.similaritySearch(SearchRequest.builder()
                    .query("")
                    .topK(1)
                    .filterExpression(META_KNOWLEDGE_BASE_ID + " == '" + properties.getKnowledgeBaseId() + "'")
                    .build());
            return all.size();
        } catch (Exception ex) {
            log.warn("查询知识库文档数失败: error={}", ex.getMessage());
            return -1;
        }
    }

    /**
     * 记录检索结果日志，便于调试检索质量。
     */
    private void logSearchResults(String question, List<Document> results) {
        if (results == null || results.isEmpty()) {
            log.warn("检索无结果: question={}", TextUtils_preview(question));
            return;
        }
        log.info("检索完成: resultCount={}", results.size());
        for (int i = 0; i < results.size(); i++) {
            Document doc = results.get(i);
            Map<String, Object> meta = doc.getMetadata();
            Double score = extractScore(meta);
            String fileName = String.valueOf(meta.getOrDefault(META_FILE_NAME, "?"));
            log.debug("检索结果 #{}: file={}, score={}, preview={}",
                    i + 1, fileName, score, TextUtils_preview(doc.getText()));
        }
    }

    /**
     * 从 metadata 提取相似度分数（不同向量库实现方式不同，兼容处理）。
     */
    private Double extractScore(Map<String, Object> metadata) {
        Object distance = metadata.get("distance");
        if (distance instanceof Number num) {
            return num.doubleValue();
        }
        Object score = metadata.get("score");
        if (score instanceof Number num) {
            return num.doubleValue();
        }
        return null;
    }

    /**
     * 日志预览工具（避免直接依赖 utils 形成循环，保持本类自洽）。
     */
    private static String TextUtils_preview(String text) {
        if (text == null) {
            return "";
        }
        String compact = text.replaceAll("\\s+", " ").trim();
        return compact.length() <= 100 ? compact : compact.substring(0, 100) + "...";
    }
}
