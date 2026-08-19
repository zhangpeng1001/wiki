package com.tudou.agent.wiki.util;

import java.nio.file.Path;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.tudou.agent.wiki.domain.StandardPart;

/**
 * 标准 PDF 文件名解析器。
 *
 * <p>当前资料文件名形如“实景三维质检大数据支撑库 时空数据规范 第2部分 检测点.pdf”。
 * 解析出的部分编号和部分名称会进入 Wiki 文件名、向量 metadata、按部分检索过滤条件和日志，因此集中维护。</p>
 */
public final class StandardFileNameParser {

    private static final Pattern PART_PATTERN = Pattern.compile("第\\s*(\\d+)\\s*部分\\s*([^.]*)\\.pdf$", Pattern.CASE_INSENSITIVE);

    private StandardFileNameParser() {
    }

    /**
     * 从 PDF 路径和哈希构造规范部分信息。
     *
     * @param pdfPath PDF 文件路径。
     * @param sha256 文件 SHA-256。
     * @return StandardPart；若文件名无法匹配，会使用 0 和去扩展名文件名兜底。
     */
    public static StandardPart parse(Path pdfPath, String sha256) {
        String fileName = pdfPath.getFileName().toString();
        Matcher matcher = PART_PATTERN.matcher(fileName);
        if (matcher.find()) {
            int partNumber = Integer.parseInt(matcher.group(1));
            String partName = matcher.group(2).trim();
            return new StandardPart(partNumber, partName, fileName, pdfPath, sha256);
        }
        String fallbackName = fileName.replaceFirst("(?i)\\.pdf$", "");
        return new StandardPart(0, fallbackName, fileName, pdfPath, sha256);
    }
}
