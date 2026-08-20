package com.tudou.agent.wiki.util;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Markdown 页面元信息工具。
 *
 * <p>LLM Wiki 的文件最终仍是普通 Markdown。服务端只约定少量轻量规则：一级标题作为标题，
 * YAML/frontmatter 中的字段用于目录展示，正文中的“原始来源”用于追溯。解析逻辑保持简单透明，
 * 便于后续人工直接编辑 Wiki 页面。</p>
 */
public final class MarkdownUtils {

    private static final Pattern TITLE_PATTERN = Pattern.compile("(?m)^#\\s+(.+?)\\s*$");
    private static final Pattern SUMMARY_PATTERN = Pattern.compile("(?m)^summary:\\s*[\"']?(.+?)[\"']?\\s*$");
    private static final Pattern PART_PATTERN = Pattern.compile("(?m)^part_number:\\s*(\\d+)\\s*$");
    private static final Pattern SOURCE_PATTERN = Pattern.compile("(?m)^source_file:\\s*[\"']?(.+?)[\"']?\\s*$");
    private static final Pattern SOURCE_SHA256_PATTERN = Pattern.compile("(?m)^source_sha256:\\s*[\"']?(.+?)[\"']?\\s*$");
    private static final Pattern SOURCE_FINGERPRINT_PATTERN = Pattern.compile("(?m)^source_fingerprint:\\s*[\"']?(.+?)[\"']?\\s*$");

    private MarkdownUtils() {
    }

    /**
     * 提取 Markdown 一级标题；若不存在则使用传入的兜底标题。
     */
    public static String title(String markdown, String fallback) {
        Matcher matcher = TITLE_PATTERN.matcher(markdown == null ? "" : markdown);
        return matcher.find() ? matcher.group(1).trim() : fallback;
    }

    /**
     * 提取 frontmatter 摘要；若不存在则截取正文预览作为兜底。
     */
    public static String summary(String markdown) {
        String source = markdown == null ? "" : markdown;
        Matcher matcher = SUMMARY_PATTERN.matcher(source);
        if (matcher.find()) {
            return matcher.group(1).trim();
        }
        return TextUtils.preview(stripFrontMatter(source).replaceAll("(?m)^#+\\s*", ""), 160);
    }

    /**
     * 提取规范部分编号，综合页没有编号时返回 null。
     */
    public static Integer partNumber(String markdown) {
        Matcher matcher = PART_PATTERN.matcher(markdown == null ? "" : markdown);
        return matcher.find() ? Integer.parseInt(matcher.group(1)) : null;
    }

    /**
     * 提取来源 PDF 文件名。
     */
    public static String sourceFile(String markdown) {
        Matcher matcher = SOURCE_PATTERN.matcher(markdown == null ? "" : markdown);
        return matcher.find() ? matcher.group(1).trim() : null;
    }

    /**
     * 提取 frontmatter 中的 source_sha256 字段（来源页用，标识单一 PDF 的 SHA-256）。
     */
    public static String sourceFileSha256(String markdown) {
        Matcher matcher = SOURCE_SHA256_PATTERN.matcher(markdown == null ? "" : markdown);
        return matcher.find() ? matcher.group(1).trim() : null;
    }

    /**
     * 提取 frontmatter 中的 source_fingerprint 字段（主题页用，标识全部来源页的组合指纹）。
     */
    public static String sourceFingerprint(String markdown) {
        Matcher matcher = SOURCE_FINGERPRINT_PATTERN.matcher(markdown == null ? "" : markdown);
        return matcher.find() ? matcher.group(1).trim() : null;
    }

    /**
     * 去除 YAML frontmatter，避免摘要和检索预览被元数据污染。
     */
    public static String stripFrontMatter(String markdown) {
        if (markdown == null) {
            return "";
        }
        if (markdown.startsWith("---")) {
            int end = markdown.indexOf("\n---", 3);
            if (end >= 0) {
                return markdown.substring(end + 4).stripLeading();
            }
        }
        return markdown;
    }

    /**
     * 生成 Markdown 安全的单行 frontmatter 字符串。
     */
    public static String yamlString(String value) {
        String escaped = value == null ? "" : value.replace("\\", "\\\\").replace("\"", "\\\"");
        return "\"" + escaped + "\"";
    }
}
