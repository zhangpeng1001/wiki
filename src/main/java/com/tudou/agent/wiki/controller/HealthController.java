package com.tudou.agent.wiki.controller;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.tudou.agent.wiki.config.QualityWikiProperties;
import com.tudou.agent.wiki.service.WikiIndexGenerateService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 健康检查控制器。
 *
 * <p>纯 LLM Wiki 范式：删除了 Milvus 连接状态、向量库文档数字段。
 * 保留服务状态、知识库标识、PDF 清单、Wiki 页数与 LLM 配置状态，便于运维与前端展示。</p>
 */
@RestController
@RequestMapping("/api")
public class HealthController {

    private static final Logger log = LoggerFactory.getLogger(HealthController.class);

    private final QualityWikiProperties properties;
    private final WikiIndexGenerateService wikiIndexGenerateService;

    public HealthController(QualityWikiProperties properties,
                             WikiIndexGenerateService wikiIndexGenerateService) {
        this.properties = properties;
        this.wikiIndexGenerateService = wikiIndexGenerateService;
    }

    /**
     * 健康检查。
     *
     * @return 服务状态、知识库标识、目录、PDF 清单、Wiki 页数等。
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

        // LLM 配置概览（不暴露 api-key）。
        Map<String, Object> llm = new LinkedHashMap<>();
        llm.put("callTimeoutSeconds", properties.getLlmCallTimeoutSeconds());
        llm.put("maxRetries", properties.getLlmMaxRetries());
        llm.put("retryBackoffMs", properties.getLlmRetryBackoffMs());
        llm.put("chunkSize", properties.getLlmChunkSize());
        llm.put("parallelSourcePageEnabled", properties.isParallelSourcePageEnabled());
        result.put("llmConfig", llm);

        // 标准目录 PDF 清单。
        List<String> pdfFiles = listPdfFiles(properties.getStandardDir());
        result.put("standardPdfCount", pdfFiles.size());
        result.put("standardPdfs", pdfFiles);

        // Wiki 页面数。
        int wikiPageCount = wikiIndexGenerateService.scanWikiPageCount();
        result.put("wikiPageCount", wikiPageCount);
        result.put("wikiReady", wikiPageCount > 0);

        log.info("健康检查结果: pdfs={}, wikiPages={}",
                pdfFiles.size(), wikiPageCount);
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
