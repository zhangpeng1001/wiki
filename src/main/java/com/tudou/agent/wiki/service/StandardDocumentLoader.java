package com.tudou.agent.wiki.service;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Stream;

import com.tudou.agent.wiki.config.QualityWikiProperties;
import com.tudou.agent.wiki.domain.PdfPage;
import com.tudou.agent.wiki.domain.StandardDocument;
import com.tudou.agent.wiki.domain.StandardPart;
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
 * 原始标准 PDF 加载器。
 *
 * <p>LLM Wiki 架构中，{@code standard/} 是不可变事实来源。该服务只负责发现 PDF、计算哈希、
 * 通过 Spring AI 的 {@link PagePdfDocumentReader} 抽取页级文本，并把页码、部分编号等元数据保留下来。
 * 后续 Wiki 生成、来源追踪和按部分过滤都依赖这些元数据。</p>
 */
@Service
public class StandardDocumentLoader {

    private static final Logger log = LoggerFactory.getLogger(StandardDocumentLoader.class);

    private final QualityWikiProperties properties;

    public StandardDocumentLoader(QualityWikiProperties properties) {
        this.properties = properties;
    }

    /**
     * 加载全部标准 PDF。
     *
     * @return 按部分编号和文件名排序后的标准文档列表。
     */
    public List<StandardDocument> loadAll() {
        Path standardDir = properties.getStandardDir().toAbsolutePath().normalize();
        StopWatch stopWatch = new StopWatch("load-standard-pdfs");
        stopWatch.start();
        log.info("开始扫描标准 PDF 目录: standardDir={}", standardDir);

        if (!Files.isDirectory(standardDir)) {
            log.error("标准 PDF 目录不存在或不是目录: standardDir={}", standardDir);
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
            log.error("标准 PDF 目录为空: standardDir={}", standardDir);
            throw new IllegalStateException("标准 PDF 目录中没有 PDF 文件: " + standardDir);
        }

        List<StandardDocument> documents = pdfFiles.stream()
                .map(this::loadOne)
                .sorted(Comparator.comparing((StandardDocument doc) -> doc.part().partNumber())
                        .thenComparing(doc -> doc.part().fileName()))
                .toList();
        stopWatch.stop();

        int totalPages = documents.stream().mapToInt(doc -> doc.pages().size()).sum();
        log.info("标准 PDF 加载完成: pdfCount={}, totalPages={}, elapsedMs={}",
                documents.size(), totalPages, stopWatch.getTotalTimeMillis());
        return documents;
    }

    /**
     * 加载单份 PDF，并保留页级文本。
     *
     * @param pdfPath PDF 路径。
     * @return 标准文档对象。
     */
    public StandardDocument loadOne(Path pdfPath) {
        Path normalizedPath = pdfPath.toAbsolutePath().normalize();
        String sha256 = HashUtils.sha256(normalizedPath);
        StandardPart part = StandardFileNameParser.parse(normalizedPath, sha256);
        StopWatch stopWatch = new StopWatch("load-pdf-" + part.slug());
        stopWatch.start();
        log.info("开始读取 PDF: fileName={}, part={}, sha256={}", part.fileName(), part.partNumber(), sha256);

        PdfDocumentReaderConfig config = PdfDocumentReaderConfig.builder()
                // 每页一个 Document，后续来源追踪才能定位到原 PDF 页码。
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
        log.info("PDF 读取完成: fileName={}, pageCount={}, nonBlankPages={}, elapsedMs={}, preview={}",
                part.fileName(), rawPages.size(), pages.size(), stopWatch.getTotalTimeMillis(),
                pages.isEmpty() ? "" : TextUtils.preview(pages.get(0).text(), 120));
        return new StandardDocument(part, pages);
    }

    /**
     * 将 Spring AI PDF reader 的 Document 转成业务页对象。
     *
     * <p>PagePdfDocumentReader 会在 metadata 中写入起止页码；为了兼容未来 Spring AI 字段变化，
     * 如果 metadata 缺失，就使用列表顺序之外的保守兜底值 0，并在日志中暴露 metadata 方便排查。</p>
     */
    private PdfPage toPdfPage(StandardPart part, Document document) {
        Object startPage = document.getMetadata().get(PagePdfDocumentReader.METADATA_START_PAGE_NUMBER);
        int pageNumber = toInt(startPage, 0);
        String cleaned = TextUtils.cleanPdfText(document.getText());
        log.debug("PDF 页文本抽取: fileName={}, page={}, textLength={}, metadata={}",
                part.fileName(), pageNumber, cleaned.length(), document.getMetadata());
        return new PdfPage(part, pageNumber, cleaned);
    }

    /**
     * 宽松转换页码 metadata。PDF reader 不同版本可能返回 Integer、Long 或字符串。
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
}
