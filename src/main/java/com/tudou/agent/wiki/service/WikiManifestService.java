package com.tudou.agent.wiki.service;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tudou.agent.wiki.config.QualityWikiProperties;
import com.tudou.agent.wiki.domain.StandardDocument;
import com.tudou.agent.wiki.domain.WikiManifest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * Wiki manifest 读写与一致性判断服务。
 *
 * <p>manifest 的职责是回答一个关键问题：当前 {@code standard/} 下的 PDF 是否与上次摄取相同。
 * 如果完全相同且用户没有要求 rebuild，就可以直接复用现有 Wiki，减少模型调用成本。</p>
 *
 * <p>纯 LLM Wiki 范式下，manifest 不再记录向量 chunk 数，只记录 PDF 来源 SHA-256 与 Wiki 页数。
 * 按文档粒度的复用判断由各 Service 自行通过 frontmatter source_sha256 完成，
 * 本服务只提供全局级（全部 PDF 是否一致）的快速跳过判断。</p>
 */
@Service
public class WikiManifestService {

    public static final String MANIFEST_FILE_NAME = "wiki-manifest.json";

    private static final Logger log = LoggerFactory.getLogger(WikiManifestService.class);

    private final QualityWikiProperties properties;
    private final ObjectMapper objectMapper;

    public WikiManifestService(QualityWikiProperties properties, ObjectMapper objectMapper) {
        this.properties = properties;
        this.objectMapper = objectMapper;
    }

    /**
     * 读取现有 manifest。
     *
     * @return manifest 可选值；文件不存在或解析失败时返回 empty 并记录日志。
     */
    public Optional<WikiManifest> read() {
        Path path = manifestPath();
        if (!Files.exists(path)) {
            log.info("manifest 不存在，视为首次摄取: path={}", path);
            return Optional.empty();
        }
        try {
            WikiManifest manifest = objectMapper.readValue(path.toFile(), WikiManifest.class);
            log.info("读取 manifest 完成: path={}, sourceCount={}, wikiPageCount={}",
                    path, manifest.sources().size(), manifest.wikiPageCount());
            return Optional.of(manifest);
        } catch (IOException ex) {
            log.warn("manifest 解析失败，将触发重新摄取: path={}, error={}", path, ex.getMessage());
            return Optional.empty();
        }
    }

    /**
     * 写入 manifest。
     *
     * @param documents     本次摄取的标准文档列表。
     * @param wikiPageCount 生成的 Wiki 页面总数。
     */
    public void write(List<StandardDocument> documents, int wikiPageCount) {
        WikiManifest manifest = new WikiManifest(
                1,
                properties.getKnowledgeBaseId(),
                Instant.now(),
                documents.stream()
                        .map(doc -> new WikiManifest.SourceEntry(
                                doc.part().fileName(),
                                doc.part().partNumber(),
                                doc.part().sha256(),
                                doc.pages().size()))
                        .sorted(Comparator.comparing(WikiManifest.SourceEntry::partNumber)
                                .thenComparing(WikiManifest.SourceEntry::fileName))
                        .toList(),
                wikiPageCount
        );
        Path path = manifestPath();
        try {
            Files.createDirectories(path.getParent());
            objectMapper.writerWithDefaultPrettyPrinter().writeValue(path.toFile(), manifest);
            log.info("写入 manifest 完成: path={}, sourceCount={}, wikiPageCount={}",
                    path, manifest.sources().size(), manifest.wikiPageCount());
        } catch (IOException ex) {
            throw new IllegalStateException("写入 manifest 失败: " + path, ex);
        }
    }

    /**
     * 判断当前 PDF 来源是否与上次 manifest 完全一致。
     *
     * @param documents 当前扫描到的标准文档。
     * @return true 表示文件名、部分编号和 SHA-256 都一致，可以跳过重新生成 Wiki。
     */
    public boolean sourcesUnchanged(List<StandardDocument> documents) {
        Optional<WikiManifest> optional = read();
        if (optional.isEmpty()) {
            return false;
        }
        WikiManifest manifest = optional.get();
        List<WikiManifest.SourceEntry> current = documents.stream()
                .map(doc -> new WikiManifest.SourceEntry(
                        doc.part().fileName(), doc.part().partNumber(), doc.part().sha256(), doc.pages().size()))
                .sorted(Comparator.comparing(WikiManifest.SourceEntry::partNumber)
                        .thenComparing(WikiManifest.SourceEntry::fileName))
                .toList();
        List<WikiManifest.SourceEntry> previous = manifest.sources().stream()
                .sorted(Comparator.comparing(WikiManifest.SourceEntry::partNumber)
                        .thenComparing(WikiManifest.SourceEntry::fileName))
                .toList();
        boolean unchanged = current.equals(previous)
                && properties.getKnowledgeBaseId().equals(manifest.knowledgeBaseId());
        log.info("比较 manifest 来源变化: unchanged={}, currentCount={}, previousCount={}",
                unchanged, current.size(), previous.size());
        return unchanged;
    }

    /**
     * manifest 文件路径。
     */
    public Path manifestPath() {
        return properties.getStorageDir().toAbsolutePath().normalize().resolve(MANIFEST_FILE_NAME);
    }
}
