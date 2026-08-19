package com.tudou.agent.wiki.controller;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.tudou.agent.wiki.config.QualityWikiProperties;
import com.tudou.agent.wiki.service.WikiIndexService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 健康检查控制器。
 *
 * <p>对应原 LlamaIndex 系统的 {@code GET /api/health}，返回服务状态、知识库标识、
 * PDF 清单、Wiki 页数、Milvus 连接与 collection 数据状态，便于运维与前端展示。</p>
 */
@RestController
@RequestMapping("/api")
public class HealthController {

    private static final Logger log = LoggerFactory.getLogger(HealthController.class);

    private final QualityWikiProperties properties;
    private final WikiIndexService wikiIndexService;

    public HealthController(QualityWikiProperties properties, WikiIndexService wikiIndexService) {
        this.properties = properties;
        this.wikiIndexService = wikiIndexService;
    }

    /**
     * 健康检查。
     *
     * @return 服务状态、知识库标识、目录、PDF 清单、Wiki 页数、向量库文档数、Milvus 连接状态等。
     */
    @GetMapping("/health")
    public Map<String, Object> health() {
        log.info("/api/health: 健康检查");
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("service", "quality-llm-wiki");
        result.put("knowledgeBaseId", properties.getKnowledgeBaseId());
        result.put("standardDir", properties.getStandardDir().toAbsolutePath().normalize().toString());
        result.put("wikiDir", properties.getWikiDir().toAbsolutePath().normalize().toString());
        result.put("storageDir", properties.getStorageDir().toAbsolutePath().normalize().toString());
        result.put("llmGenerationEnabled", properties.isLlmGenerationEnabled());

        // Milvus 连接状态（优先打印，便于前端做状态颜色）。
        var milvus = wikiIndexService.getMilvusAvailability();
        boolean milvusOk = milvus.isAvailable();
        result.put("milvusAvailable", milvusOk);
        if (!milvusOk) {
            result.put("milvusError", milvus.getLastError());
        }

        // 标准目录 PDF 清单。
        List<String> pdfFiles = listPdfFiles(properties.getStandardDir());
        result.put("standardPdfCount", pdfFiles.size());
        result.put("standardPdfs", pdfFiles);

        // Wiki 页面数。
        int wikiPageCount = wikiIndexService.scanWikiPageCount();
        result.put("wikiPageCount", wikiPageCount);
        result.put("wikiReady", wikiPageCount > 0);

        // 向量库文档数（-1 表示查询失败；Milvus 不可达时不再强制触发探测避免 10s 超时）。
        long vectorCount = milvusOk ? wikiIndexService.countKnowledgeDocuments() : -1L;
        result.put("indexedDocumentCount", vectorCount);

        log.info("健康检查结果: milvusOk={}, pdfs={}, wikiPages={}, indexed={}",
                milvusOk, pdfFiles.size(), wikiPageCount, vectorCount);
        return result;
    }

    /**
     * 列出标准目录下的 PDF 文件名。
     */
    private List<String> listPdfFiles(Path dir) {
        Path abs = dir.toAbsolutePath().normalize();
        if (!Files.isDirectory(abs)) {
            return List.of();
        }
        try (var stream = Files.list(abs)) {
            return stream.filter(p -> p.getFileName().toString().toLowerCase().endsWith(".pdf"))
                    .map(p -> p.getFileName().toString())
                    .sorted()
                    .toList();
        } catch (Exception ex) {
            log.warn("列出 PDF 文件失败: dir={}, error={}", abs, ex.getMessage());
            return List.of();
        }
    }
}
