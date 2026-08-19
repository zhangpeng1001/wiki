package com.tudou.agent.wiki.domain;

/**
 * PDF 单页文本。
 *
 * @param part 所属规范 PDF。
 * @param pageNumber 原始 PDF 页码，从 1 开始。
 * @param text 清洗后的页文本。
 */
public record PdfPage(
        StandardPart part,
        int pageNumber,
        String text
) {
}
