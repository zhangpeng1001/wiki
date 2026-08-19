package com.tudou.agent.wiki.dto;

import java.util.List;
import java.util.Map;

/**
 * 质检方案结构化响应。
 *
 * <p>字段名沿用旧 LlamaIndex/FastAPI 模块的输出格式，便于前端或下游平台平滑迁移。</p>
 *
 * @param schemeName 方案名称。
 * @param description 方案描述。
 * @param checkItem 检查项列表，每项都必须来自预定义检查项清单。
 */
public record QualitySchemeResponse(
        String schemeName,
        String description,
        List<SchemeCheckItem> checkItem
) {

    /**
     * 单个方案检查项。
     *
     * @param checkCode 平台检查项编码。
     * @param checkName 平台检查项名称，服务端会用白名单中的标准名称覆盖模型输出。
     * @param params 检查参数，缺失的必需参数会补为 null，保证下游拿到稳定键集合。
     */
    public record SchemeCheckItem(
            String checkCode,
            String checkName,
            Map<String, Object> params
    ) {
    }
}
