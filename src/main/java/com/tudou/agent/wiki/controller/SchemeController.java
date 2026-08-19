package com.tudou.agent.wiki.controller;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.tudou.agent.wiki.config.QualityWikiProperties;
import com.tudou.agent.wiki.dto.CheckItemDto;
import com.tudou.agent.wiki.dto.IntentResult;
import com.tudou.agent.wiki.dto.QualitySchemeResponse;
import com.tudou.agent.wiki.dto.RejectedResponse;
import com.tudou.agent.wiki.dto.SchemeRequest;
import com.tudou.agent.wiki.service.CheckItemCatalog;
import com.tudou.agent.wiki.service.SchemeGeneratorService;
import com.tudou.agent.wiki.service.SchemeIntentService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

/**
 * 质检方案编排控制器。
 *
 * <p>对应原 LlamaIndex 系统的 {@code scheme_api}：检查项清单查询与自然语言方案生成。</p>
 */
@RestController
@RequestMapping("/api/scheme")
public class SchemeController {

    private static final Logger log = LoggerFactory.getLogger(SchemeController.class);

    private final CheckItemCatalog checkItemCatalog;
    private final SchemeIntentService schemeIntentService;
    private final SchemeGeneratorService schemeGeneratorService;
    private final QualityWikiProperties properties;

    public SchemeController(CheckItemCatalog checkItemCatalog,
                           SchemeIntentService schemeIntentService,
                           SchemeGeneratorService schemeGeneratorService,
                           QualityWikiProperties properties) {
        this.checkItemCatalog = checkItemCatalog;
        this.schemeIntentService = schemeIntentService;
        this.schemeGeneratorService = schemeGeneratorService;
        this.properties = properties;
    }

    /**
     * 返回预定义检查项清单，供前端展示与选择。
     */
    @GetMapping("/check-items")
    public Map<String, Object> getCheckItems() {
        log.info("/api/scheme/check-items: 返回检查项清单");
        List<CheckItemDto> items = checkItemCatalog.list();
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("data", items);
        result.put("count", items.size());
        return result;
    }

    /**
     * 根据自然语言需求生成质检方案。
     *
     * <p>流程：意图识别 → 非质检要求返回引导提示 → 检索 Wiki 上下文 → LLM 生成结构化方案
     * → 白名单校验与参数补齐。</p>
     *
     * @param request 方案请求。
     * @return 质检方案或被拒绝响应。
     */
    @PostMapping("/generate")
    public Object generate(@RequestBody SchemeRequest request) {
        String requirement = request.normalizedRequirement();
        if (requirement.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "需求描述不能为空");
        }
        int contextTopK = request.normalizedContextTopK(properties.getDefaultTopK(), properties.getMaxTopK());
        log.info("/api/scheme/generate: requirement={}, contextTopK={}", preview(requirement), contextTopK);

        // 1. 意图识别：判断用户输入是否为质检方案要求。
        IntentResult intent = schemeIntentService.recognize(requirement);
        if (!intent.isQualityRequirement()) {
            log.info("意图识别拒绝: reason={}", intent.reason());
            return new RejectedResponse("rejected",
                    "未识别到质检方案要求，请输入具体的质检需求。",
                    intent.suggestion());
        }

        // 2. 方案生成。
        try {
            SchemeGeneratorService.SchemeResult result =
                    schemeGeneratorService.generate(requirement, contextTopK);
            QualitySchemeResponse scheme = result.scheme();
            log.info("方案生成成功: schemeName={}, checkItems={}",
                    scheme.schemeName(), scheme.checkItem() == null ? 0 : scheme.checkItem().size());
            return scheme;
        } catch (Exception ex) {
            log.error("方案生成失败: requirement={}, error={}", preview(requirement), ex.getMessage(), ex);
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR,
                    "质检方案生成失败: " + ex.getMessage(), ex);
        }
    }

    private String preview(String text) {
        if (text == null) {
            return "";
        }
        String compact = text.replaceAll("\\s+", " ").trim();
        return compact.length() <= 100 ? compact : compact.substring(0, 100) + "...";
    }
}
