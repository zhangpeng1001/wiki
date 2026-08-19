package com.tudou.agent.wiki.domain;

import java.nio.file.Path;

/**
 * LLM Wiki Markdown 页面。
 *
 * @param id 页面稳定 ID，通常由相对路径去扩展名生成。
 * @param title 页面标题。
 * @param category 页面分类。
 * @param relativePath 相对 wiki 根目录的路径。
 * @param absolutePath 文件绝对路径。
 * @param content Markdown 正文。
 * @param partNumber 关联的规范部分编号；跨文档页面可为空。
 * @param sourceFile 原始 PDF 文件名；综合页可为空。
 */
public record WikiPage(
        String id,
        String title,
        String category,
        Path relativePath,
        Path absolutePath,
        String content,
        Integer partNumber,
        String sourceFile
) {
}
