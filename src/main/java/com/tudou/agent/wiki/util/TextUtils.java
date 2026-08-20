package com.tudou.agent.wiki.util;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * 文本清洗与截断工具。
 *
 * <p>PDF 抽取文本常见问题包括重复空行、孤立页码、目录点线和超长空白。集中清洗能保证 Wiki 生成、
 * 缓存写入和日志预览使用同一套规则，减少"同一内容在不同模块表现不一致"的调试成本。</p>
 *
 * <p>纯 LLM Wiki 范式下不再需要抽取式降级，因此删除 {@code extractRequirementLines} 方法。</p>
 */
public final class TextUtils {

    private static final Pattern PAGE_NUMBER_LINE = Pattern.compile("^\\s*[IVXLCDMivxlcdm\\d]+\\s*$");
    private static final Pattern CATALOG_DOT_LINE = Pattern.compile(".*[.．。]{6,}.*");
    private static final Pattern MULTI_SPACE = Pattern.compile("[ \\t\\x0B\\f\\r]+");

    private TextUtils() {
    }

    /**
     * 清理 PDF 单页文本。
     *
     * @param text PDF reader 抽取出的原始文本。
     * @return 去掉明显页码、重复空白后的文本；不会删除业务条款内容。
     */
    public static String cleanPdfText(String text) {
        if (text == null || text.isBlank()) {
            return "";
        }
        List<String> lines = new ArrayList<>();
        boolean previousBlank = false;
        for (String rawLine : text.split("\\R")) {
            String line = MULTI_SPACE.matcher(rawLine.stripTrailing()).replaceAll(" ");
            if (PAGE_NUMBER_LINE.matcher(line).matches()) {
                continue;
            }
            if (line.isBlank()) {
                if (!previousBlank) {
                    lines.add("");
                }
                previousBlank = true;
                continue;
            }
            previousBlank = false;
            lines.add(line.strip());
        }
        return String.join("\n", lines).trim();
    }

    /**
     * 把多行文本压缩成日志/来源预览。
     *
     * @param text 原始文本。
     * @param maxLength 最大字符数。
     * @return 单行预览文本，超长时追加省略号。
     */
    public static String preview(String text, int maxLength) {
        if (text == null) {
            return "";
        }
        String compact = text.replaceAll("\\s+", " ").trim();
        if (compact.length() <= maxLength) {
            return compact;
        }
        return compact.substring(0, Math.max(0, maxLength)) + "...";
    }
}
