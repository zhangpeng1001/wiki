package com.tudou.agent.wiki.service;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Stream;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tudou.agent.wiki.config.QualityWikiProperties;
import com.tudou.agent.wiki.domain.PdfPage;
import com.tudou.agent.wiki.domain.StandardDocument;
import com.tudou.agent.wiki.domain.StandardPart;
import com.tudou.agent.wiki.dto.PdfCacheEntry;
import com.tudou.agent.wiki.util.HashUtils;
import com.tudou.agent.wiki.util.StandardFileNameParser;
import com.tudou.agent.wiki.util.TextUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.document.Document;
import org.springframework.ai.reader.ExtractedTextFormatter;
import org.springframework.ai.reader.pdf.PagePdfDocumentReader;
import org.springframework.ai.reader.pdf.config.PdfDocumentReaderConfig;
import org.springframework.core.io.FileSystemResource;
import org.springframework.stereotype.Service;
import org.springframework.util.StopWatch;

/**
 * PDF 文档解析服务（Step 1）。
 *
 * <p>扫描 standard/ 目录下的全部 PDF，提取页级文本。<b>核心特性：按 SHA-256 磁盘缓存</b>
 * （需求 4：PDF 文件解析过程中，必须保证之前已经完成解析的内容是可以复用的）。</p>
 *
 * <p>缓存机制：</p>
 * <ol>
 *   <li>计算 PDF 文件 SHA-256。</li>
 *   <li>查 storage/parsed-cache/&lt;sha256&gt;.json 是否存在。</li>
 *   <li>存在且校验通过 → 直接读取缓存，跳过 PDF 解析。</li>
 *   <li>不存在 → 用 PagePdfDocumentReader 解析 → 写入缓存 JSON。</li>
 *   <li>删除或修改 PDF 时，SHA-256 变化，旧缓存自然失效。</li>
 * </ol>
 */
@Service
public class PdfParseService {

    private static final Logger log = LoggerFactory.getLogger(PdfParseService.class);

    /**
     * 缓存子目录名，位于 storage 目录下。
     */
    public static final String CACHE_DIR_NAME = "parsed-cache";

    private final QualityWikiProperties properties;
    private final ObjectMapper objectMapper;

    public PdfParseService(QualityWikiProperties properties, ObjectMapper objectMapper) {
        this.properties = properties;
        this.objectMapper = objectMapper;
    }

    /**
     * 解析全部标准 PDF（带缓存）。
     *
     * @param forceReparse true 时强制忽略缓存重新解析（rebuild 模式）。
     * @return 按部分编号和文件名排序后的标准文档列表。
     */
    public ParseAllResult parseAll(boolean forceReparse) {
        Path standardDir = properties.getStandardDir().toAbsolutePath().normalize();
        StopWatch stopWatch = new StopWatch("parse-pdfs");
        stopWatch.start();
        log.info("开始扫描标准 PDF 目录: standardDir={}, forceReparse={}", standardDir, forceReparse);

        if (!Files.isDirectory(standardDir)) {
            throw new IllegalStateException("标准 PDF 目录不存在: " + standardDir);
        }

        List<Path> pdfFiles;
        try (Stream<Path> stream = Files.list(standardDir)) {
            pdfFiles = stream
                    .filter(path -> path.getFileName().toString().toLowerCase().endsWith(".pdf"))
                    .sorted(Comparator.comparing(path -> path.getFileName().toString()))
                    .toList();
        } catch (IOException ex) {
            throw new IllegalStateException("扫描标准 PDF 目录失败: " + standardDir, ex);
        }

        if (pdfFiles.isEmpty()) {
            throw new IllegalStateException("标准 PDF 目录中没有 PDF 文件: " + standardDir);
        }

        List<StandardDocument> documents = new ArrayList<>();
        int cacheHits = 0;
        for (Path pdfPath : pdfFiles) {
            try {
                ParseOutcome outcome = parseOne(pdfPath, forceReparse);
                documents.add(outcome.document());
                if (outcome.cacheHit()) {
                    cacheHits++;
                }
            } catch (Exception ex) {
                log.error("PDF 解析失败，跳过: fileName={}, error={}",
                        pdfPath.getFileName(), ex.getMessage(), ex);
            }
        }

        documents.sort(Comparator.comparing((StandardDocument doc) -> doc.part().partNumber())
                .thenComparing(doc -> doc.part().fileName()));

        stopWatch.stop();
        int totalPages = documents.stream().mapToInt(doc -> doc.pages().size()).sum();
        log.info("PDF 解析完成: pdfCount={}, totalPages={}, cacheHits={}, elapsedMs={}",
                documents.size(), totalPages, cacheHits, stopWatch.getTotalTimeMillis());
        return new ParseAllResult(documents, cacheHits);
    }

    /**
     * 解析单份 PDF（带缓存）。
     *
     * @param pdfPath PDF 路径。
     * @param forceReparse 是否强制忽略缓存。
     * @return 解析结果（文档 + 是否命中缓存）。
     */
    public ParseOutcome parseOne(Path pdfPath, boolean forceReparse) {
        Path normalizedPath = pdfPath.toAbsolutePath().normalize();
        String sha256 = HashUtils.sha256(normalizedPath);
        StandardPart part = StandardFileNameParser.parse(normalizedPath, sha256);

        // 1. 查缓存（非强制重新解析时）。
        Path cachePath = cachePath(sha256);
        if (!forceReparse && Files.exists(cachePath)) {
            try {
                PdfCacheEntry entry = objectMapper.readValue(cachePath.toFile(), PdfCacheEntry.class);
                if (entry != null && sha256.equals(entry.sha256())) {
                    StandardDocument doc = fromCacheEntry(entry, normalizedPath);
                    log.info("PDF 缓存命中，跳过解析: fileName={}, sha256={}, pages={}",
                            part.fileName(), sha256, doc.pages().size());
                    return new ParseOutcome(doc, true);
                }
            } catch (Exception ex) {
                log.warn("缓存读取失败，将重新解析: fileName={}, error={}", part.fileName(), ex.getMessage());
            }
        }

        // 2. 缓存未命中或失效，执行 PDF 解析。
        StopWatch stopWatch = new StopWatch("parse-pdf-" + part.slug());
        stopWatch.start();
        log.info("开始解析 PDF: fileName={}, part={}, sha256={}", part.fileName(), part.partNumber(), sha256);

        PdfDocumentReaderConfig config = PdfDocumentReaderConfig.builder()
                .withPagesPerDocument(1)
                .withPageTopMargin(0)
                .withPageBottomMargin(0)
                .withPageExtractedTextFormatter(ExtractedTextFormatter.builder()
                        .withLeftAlignment(true)
                        .withNumberOfTopTextLinesToDelete(0)
                        .withNumberOfBottomTextLinesToDelete(0)
                        .build())
                .build();

        PagePdfDocumentReader reader = new PagePdfDocumentReader(new FileSystemResource(normalizedPath), config);
        List<Document> rawPages = reader.read();
        List<PdfPage> pages = rawPages.stream()
                .map(document -> toPdfPage(part, document))
                .filter(page -> !page.text().isBlank())
                .toList();

        stopWatch.stop();
        log.info("PDF 解析完成: fileName={}, pageCount={}, nonBlankPages={}, elapsedMs={}",
                part.fileName(), rawPages.size(), pages.size(), stopWatch.getTotalTimeMillis());

        StandardDocument doc = new StandardDocument(part, pages);

        // 3. 写缓存。
        writeCache(doc, cachePath);

        return new ParseOutcome(doc, false);
    }

    /**
     * 从缓存条目重建 StandardDocument。
     */
    private StandardDocument fromCacheEntry(PdfCacheEntry entry, Path pdfPath) {
        StandardPart part = new StandardPart(entry.partNumber(), entry.partName(),
                entry.fileName(), pdfPath, entry.sha256());
        List<PdfPage> pages = new ArrayList<>();
        for (PdfCacheEntry.CachedPage cached : entry.pages()) {
            pages.add(new PdfPage(part, cached.pageNumber(), cached.text()));
        }
        return new StandardDocument(part, pages);
    }

    /**
     * 写入缓存 JSON。
     */
    private void writeCache(StandardDocument doc, Path cachePath) {
        try {
            Files.createDirectories(cachePath.getParent());
            List<PdfCacheEntry.CachedPage> cachedPages = new ArrayList<>();
            for (PdfPage page : doc.pages()) {
                cachedPages.add(new PdfCacheEntry.CachedPage(page.pageNumber(), page.text()));
            }
            PdfCacheEntry entry = new PdfCacheEntry(
                    doc.part().partNumber(),
                    doc.part().partName(),
                    doc.part().fileName(),
                    doc.part().sha256(),
                    cachedPages);
            objectMapper.writerWithDefaultPrettyPrinter().writeValue(cachePath.toFile(), entry);
            log.debug("写入 PDF 缓存: path={}, pages={}", cachePath, cachedPages.size());
        } catch (IOException ex) {
            log.warn("写入 PDF 缓存失败（不影响主流程）: path={}, error={}", cachePath, ex.getMessage());
        }
    }

    /**
     * 将 Spring AI PDF reader 的 Document 转成业务页对象。
     */
    private PdfPage toPdfPage(StandardPart part, Document document) {
        Object startPage = document.getMetadata().get(PagePdfDocumentReader.METADATA_START_PAGE_NUMBER);
        int pageNumber = toInt(startPage, 0);
        String cleaned = TextUtils.cleanPdfText(document.getText());
        log.debug("PDF 页文本抽取: fileName={}, page={}, textLength={}", part.fileName(), pageNumber, cleaned.length());
        return new PdfPage(part, pageNumber, cleaned);
    }

    /**
     * 宽松转换页码 metadata。
     */
    private int toInt(Object value, int fallback) {
        if (value instanceof Number number) {
            return number.intValue();
        }
        if (value instanceof String text) {
            try {
                return Integer.parseInt(text.trim());
            } catch (NumberFormatException ignored) {
                return fallback;
            }
        }
        return fallback;
    }

    /**
     * 缓存文件路径：storage/parsed-cache/<sha256>.json
     */
    private Path cachePath(String sha256) {
        return properties.getStorageDir().toAbsolutePath().normalize()
                .resolve(CACHE_DIR_NAME)
                .resolve(sha256 + ".json");
    }

    /**
     * 解析结果（文档 + 是否命中缓存）。
     */
    public record ParseOutcome(StandardDocument document, boolean cacheHit) {
    }

    /**
     * parseAll 结果（文档列表 + 缓存命中数）。
     */
    public record ParseAllResult(List<StandardDocument> documents, int cacheHits) {
    }
}
