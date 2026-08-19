package com.tudou.agent.wiki.domain;

import java.util.List;

/**
 * 一份规范 PDF 的完整抽取结果。
 *
 * @param part 规范基础信息。
 * @param pages 清洗后的页级文本，保留页码便于来源追踪。
 */
public record StandardDocument(
        StandardPart part,
        List<PdfPage> pages
) {

    /**
     * 把所有页文本拼成完整正文，保留页码标记，供 Wiki 生成 prompt 和 source markdown 使用。
     */
    public String fullTextWithPageMarkers() {
        StringBuilder builder = new StringBuilder();
        for (PdfPage page : pages) {
            if (page.text() == null || page.text().isBlank()) {
                continue;
            }
            builder.append("<!-- 第 ").append(page.pageNumber()).append(" 页 -->\n");
            builder.append(page.text()).append("\n\n");
        }
        return builder.toString().trim();
    }

    /**
     * 返回无页码标记的正文，适合抽取式兜底摘要和关键词扫描。
     */
    public String fullText() {
        StringBuilder builder = new StringBuilder();
        for (PdfPage page : pages) {
            if (page.text() != null && !page.text().isBlank()) {
                builder.append(page.text()).append("\n");
            }
        }
        return builder.toString().trim();
    }
}
