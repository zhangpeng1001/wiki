package com.tudou.agent.wiki.dto;

/**
 * 单步摄取结果。
 *
 * <p>分步摄取时每一步返回的结果，含步骤名、状态、计数与消息。
 * 前端分步摄取页面据此展示每步执行状态。</p>
 *
 * @param step 步骤标识：parse-pdfs / compile-sources / generate-topics / generate-index。
 * @param status 状态：ok / failed。
 * @param message 面向前端的说明。
 * @param count 该步骤产出数量（解析 PDF 数 / 编译来源页数 / 主题页数 / 索引文件数）。
 * @param skipped 是否跳过（如 PDF 未变化跳过重新解析）。
 * @param cacheHits 缓存命中数（仅 Step 1 有意义，其他步骤为 0）。
 */
public record IngestStepResult(
        String step,
        String status,
        String message,
        int count,
        boolean skipped,
        int cacheHits
) {

    /**
     * 快速构造成功结果。
     */
    public static IngestStepResult ok(String step, String message, int count) {
        return new IngestStepResult(step, "ok", message, count, false, 0);
    }

    /**
     * 快速构造失败结果。
     */
    public static IngestStepResult failed(String step, String message) {
        return new IngestStepResult(step, "failed", message, 0, false, 0);
    }
}
