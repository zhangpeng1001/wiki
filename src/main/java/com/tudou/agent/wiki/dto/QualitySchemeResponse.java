package com.tudou.agent.wiki.dto;

import java.util.List;
import java.util.Map;

import com.fasterxml.jackson.annotation.JsonAlias;
import com.fasterxml.jackson.annotation.JsonProperty;

/**
 * 质检方案结构化响应。
 *
 * <p>字段名沿用旧 LlamaIndex/FastAPI 模块的输出格式，便于前端或下游平台平滑迁移。</p>
 *
 * <p>检查项中的图层名称统一放在 {@code dataName} 顶层字段，规则参数放在 {@code params}。
 * 这样做与参考项目的 {@code QualityScheme/CheckItem} 模型一致，可以避免同一份方案里既出现
 * {@code data_name} 又出现 {@code dataName}，降低前端展示和下游执行时的参数歧义。</p>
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
     * @param dataName 被检查图层名称，与 checkCode 同级；兼容接收旧模型输出中的 data_name，但对外序列化为 dataName。
     * @param params 规则特有检查参数，不包含 dataName；缺失的必需参数会补为 null，保证下游拿到稳定键集合。
     */
    public record SchemeCheckItem(
            String checkCode,
            String checkName,
            @JsonProperty("dataName") @JsonAlias({"data_name", "dataName"}) String dataName,
            Map<String, Object> params
    ) {
    }
}
