package com.tudou.agent.wiki.dto;

import java.util.List;

import com.fasterxml.jackson.annotation.JsonProperty;

/**
 * 质检平台预定义检查项。
 *
 * <p>方案编排时 LLM 只能从该白名单中选择 {@code checkCode}，服务端会再次校验并过滤非法值，
 * 避免模型凭空创造平台不存在的检查项。</p>
 *
 * @param checkCode 检查项唯一编码。
 * @param checkName 检查项中文名称。
 * @param checkDesc 检查项业务说明。
 * @param checkObjType 检查对象类型，当前多为 VECTOR。
 * @param checkParam 原始参数 JSON 字符串，保留给前端展示。
 * @param checkRequestUrl 执行检查时对应的平台接口；首版只生成方案，不调用该接口。
 * @param paramNames 解析后的参数名列表，供提示词和参数补齐使用。
 */
public record CheckItemDto(
        String checkCode,
        String checkName,
        String checkDesc,
        String checkObjType,
        String checkParam,
        String checkRequestUrl,
        @JsonProperty("param_names") List<String> paramNames
) {
}
