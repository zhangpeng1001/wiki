package com.tudou.agent.wiki.dto;

import java.util.List;

/**
 * 一键摄取汇总结果。
 *
 * <p>包含 4 个步骤的结果与整体状态。任一步骤失败时 status=failed 且后续步骤不执行。</p>
 *
 * @param status 整体状态：ok / failed。
 * @param message 整体说明。
 * @param sourceCount 参与摄取的 PDF 数量。
 * @param wikiPageCount 生成的 Wiki 页面总数（来源页 + 主题页）。
 * @param steps 各步骤结果列表。
 * @param rebuild 是否为强制重建模式。
 */
public record IngestFullResult(
        String status,
        String message,
        int sourceCount,
        int wikiPageCount,
        List<IngestStepResult> steps,
        boolean rebuild
) {
}
