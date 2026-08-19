package com.tudou.agent.wiki.domain;

import java.nio.file.Path;

/**
 * 单份时空数据规范 PDF 的基础信息。
 *
 * @param partNumber 规范部分编号，例如第 2 部分。
 * @param partName 部分名称，例如“检测点”。
 * @param fileName 原始 PDF 文件名。
 * @param path 原始 PDF 路径。
 * @param sha256 文件内容哈希，用于判断是否需要重新摄取。
 */
public record StandardPart(
        int partNumber,
        String partName,
        String fileName,
        Path path,
        String sha256
) {

    /**
     * 生成稳定 slug，供 Wiki 文件名、页面 ID 和向量 metadata 使用。
     */
    public String slug() {
        return "part" + partNumber + "_" + partName.replaceAll("[\\\\/:*?\"<>|\\s]+", "_");
    }
}
