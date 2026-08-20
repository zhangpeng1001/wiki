package com.tudou.agent.wiki.service;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import com.tudou.agent.wiki.config.QualityWikiProperties;
import com.tudou.agent.wiki.domain.WikiPage;
import com.tudou.agent.wiki.util.HashUtils;
import com.tudou.agent.wiki.util.MarkdownUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.util.StopWatch;

/**
 * 主题页生成服务（Step 3）。
 *
 * <p>综合各来源页内容，通过 LLM 生成跨文档主题页，写入 llm-wiki/topics/。
 * 主题页建立来源页间的交叉引用网络，便于 LLM 导航问答时跨文档关联知识。</p>
 *
 * <p><b>缓存复用机制（与 Step 2 风格一致）</b>：主题页 frontmatter 写入 {@code source_fingerprint}
 * 字段，值 = 全部来源页 SHA-256 排序拼接后再 SHA-256。非 rebuild 模式下，若现有主题页
 * 的 {@code source_fingerprint} 与当前计算的指纹一致，跳过 LLM 调用直接复用现有文件。
 * 任一来源页变化（PDF 替换、强制重编译）→ 指纹变化 → 主题页缓存自动失效。</p>
 *
 * <p>LLM 调用失败直接抛异常（不降级）。</p>
 */
@Service
public class TopicPageGenerateService {

    private static final Logger log = LoggerFactory.getLogger(TopicPageGenerateService.class);

    /**
     * 主题页定义：跨文档概念综合。
     */
    private static final List<TopicSpec> TOPICS = List.of(
            new TopicSpec("空间基准与坐标系", "综合各规范部分中关于空间基准、坐标系、精度要求的规定"),
            new TopicSpec("质检检查项能力域", "综合各规范部分中涉及的质检检查能力与字段规范要求"),
            new TopicSpec("数据组织与字段规范", "综合各规范部分中关于数据分类、字段定义、属性完整性的规定"));

    /**
     * 主题页编译时每个来源页允许带入的最大正文长度（避免主题页 prompt 过长）。
     */
    private static final int TOPIC_PAGE_BODY_LIMIT = 5000;

    private final QualityWikiProperties properties;
    private final LlmCallService llmCallService;

    public TopicPageGenerateService(QualityWikiProperties properties, LlmCallService llmCallService) {
        this.properties = properties;
        this.llmCallService = llmCallService;
    }

    /**
     * 生成全部主题页。
     *
     * @param sourcePages 已编译的来源页列表。
     * @param rebuild     是否强制重新生成（忽略 source_fingerprint 复用）。
     * @return 生成的主题页列表。
     */
    public List<WikiPage> generateAll(List<WikiPage> sourcePages, boolean rebuild) {
        Path wikiDir = properties.getWikiDir().toAbsolutePath().normalize();
        Path topicsDir = wikiDir.resolve("topics");
        StopWatch stopWatch = new StopWatch("generate-topics");
        stopWatch.start();
        log.info("开始生成主题页: topicCount={}, sourcePages={}, rebuild={}",
                TOPICS.size(), sourcePages.size(), rebuild);

        // 确保 topics 目录存在。
        try {
            Files.createDirectories(topicsDir);
        } catch (IOException ex) {
            throw new IllegalStateException("创建 topics 目录失败: " + topicsDir, ex);
        }

        // 计算来源页指纹（所有主题页共享同一指纹，作为缓存键）。
        String fingerprint = computeSourceFingerprint(sourcePages);
        log.info("主题页来源指纹: fingerprint={}, sourcePages={}", fingerprint, sourcePages.size());

        List<WikiPage> topicPages = new ArrayList<>();
        for (TopicSpec topic : TOPICS) {
            WikiPage page = generateOne(topic, sourcePages, wikiDir, rebuild, fingerprint);
            topicPages.add(page);
        }

        stopWatch.stop();
        log.info("主题页生成完成: topicPages={}, elapsedMs={}",
                topicPages.size(), stopWatch.getTotalTimeMillis());
        return topicPages;
    }

    /**
     * 生成单个主题页（带缓存复用）。
     *
     * <p>非 rebuild 模式下，若现有主题页 frontmatter 的 source_fingerprint 与当前指纹一致，
     * 跳过 LLM 调用直接复用现有文件。</p>
     */
    private WikiPage generateOne(TopicSpec topic, List<WikiPage> sourcePages, Path wikiDir,
                                  boolean rebuild, String fingerprint) {
        StopWatch stopWatch = new StopWatch("topic-" + topic.slug());
        stopWatch.start();

        String slug = topic.slug();
        Path relativePath = Path.of("topics", slug + ".md");
        Path absolutePath = wikiDir.resolve(relativePath);

        // 缓存复用：非 rebuild 时比对 frontmatter 的 source_fingerprint。
        if (!rebuild && Files.exists(absolutePath)) {
            try {
                String existingContent = Files.readString(absolutePath);
                String existingFingerprint = MarkdownUtils.sourceFingerprint(existingContent);
                if (fingerprint.equals(existingFingerprint)) {
                    stopWatch.stop();
                    log.info("主题页来源指纹一致，跳过 LLM 生成: topic={}, fingerprint={}",
                            topic.title(), fingerprint);
                    return new WikiPage("topics/" + slug, topic.title(), "topics",
                            relativePath, absolutePath, existingContent, null, null);
                }
                log.info("主题页来源指纹变化，将重新生成: topic={}, old={}, new={}",
                        topic.title(), existingFingerprint, fingerprint);
            } catch (IOException ex) {
                log.warn("读取现有主题页失败，将重新生成: file={}, error={}",
                        absolutePath, ex.getMessage());
            }
        }

        // LLM 生成。
        String markdown = generateTopicPageByLlm(topic, sourcePages);
        markdown = ensureTopicFrontmatter(markdown, topic, fingerprint);
        writeFile(absolutePath, markdown);

        stopWatch.stop();
        log.info("主题页生成完成: topic={}, markdownChars={}, elapsedMs={}",
                topic.title(), markdown.length(), stopWatch.getTotalTimeMillis());
        return new WikiPage("topics/" + slug, topic.title(), "topics",
                relativePath, absolutePath, markdown, null, null);
    }

    /**
     * 计算来源页指纹：所有来源页 frontmatter source_sha256 排序后拼接再 SHA-256。
     *
     * <p>设计依据：任一来源页变化（PDF 替换/重编译导致 source_sha256 变化）→ 指纹变化 → 主题页缓存失效；
     * 来源页无变化 → 指纹稳定 → 跳过 LLM 重新生成。排序保证来源页顺序不影响指纹。</p>
     */
    private String computeSourceFingerprint(List<WikiPage> sourcePages) {
        List<String> shas = new ArrayList<>();
        for (WikiPage page : sourcePages) {
            String sha = MarkdownUtils.sourceFileSha256(page.content());
            if (sha != null && !sha.isBlank()) {
                shas.add(sha);
            }
        }
        shas.sort(String::compareTo);
        return HashUtils.sha256(String.join("|", shas));
    }

    /**
     * 调用 LLM 综合各来源页内容生成主题页。
     */
    private String generateTopicPageByLlm(TopicSpec topic, List<WikiPage> sourcePages) {
        // 收集各来源页正文（去 frontmatter），拼接为主题页输入素材。
        StringBuilder sourcesText = new StringBuilder();
        for (WikiPage page : sourcePages) {
            String body = MarkdownUtils.stripFrontMatter(page.content());
            if (body.length() > TOPIC_PAGE_BODY_LIMIT) {
                body = body.substring(0, TOPIC_PAGE_BODY_LIMIT);
            }
            sourcesText.append("### ").append(page.title()).append("\n")
                    .append(body).append("\n\n");
        }

        String prompt = """
                你是实景三维质检规范知识库的编译器。请把下方「各部分来源页摘要」综合为一份跨文档主题页。

                ## 编译要求
                1. 输出 Markdown，第一段为 YAML frontmatter：
                   - title: "%s"
                   - summary: 1-2 句主题摘要
                   - category: "topics"
                2. 正文结构：
                   - # 标题
                   - ## 概述：该主题的核心要点
                   - ## 跨部分规定：综合各部分中与该主题相关的规定，标注来源（如"见第2部分 检测点"）
                   - ## 相关页面：用 Markdown 链接列出相关来源页（如 [第2部分 检测点](../sources/part2_检测点.md)）
                3. 必须基于素材综合，不得编造；素材不足时可写"暂无相关详细规定"。

                ## 主题
                %s
                说明：%s

                ## 各部分来源页摘要
                %s
                """.formatted(topic.title(), topic.title(), topic.description(), sourcesText);

        log.debug("调用 LLM 编译主题页: topic={}, promptChars={}", topic.title(), prompt.length());
        // 主题页 prompt 更长，超时放宽 1.5 倍。
        return llmCallService.callWithTimeout(
                "主题页 " + topic.title(),
                prompt,
                (int) (properties.getLlmCallTimeoutSeconds() * 1.5));
    }

    /**
     * 确保主题页包含合法 frontmatter（含 source_fingerprint 字段，用于缓存复用）。
     */
    private String ensureTopicFrontmatter(String markdown, TopicSpec topic, String fingerprint) {
        if (markdown == null) {
            markdown = "";
        }
        if (markdown.startsWith("---")) {
            // 已有 frontmatter：补齐 source_fingerprint 字段（缺失时追加）。
            String existingFp = MarkdownUtils.sourceFingerprint(markdown);
            if (existingFp == null) {
                // frontmatter 末尾插入 source_fingerprint。
                int end = markdown.indexOf("\n---", 3);
                if (end >= 0) {
                    String fpLine = "source_fingerprint: " + MarkdownUtils.yamlString(fingerprint) + "\n";
                    return markdown.substring(0, end + 1) + fpLine + markdown.substring(end + 1);
                }
            }
            return markdown;
        }
        return "---\n"
                + "title: " + MarkdownUtils.yamlString(topic.title()) + "\n"
                + "summary: \"" + topic.description() + "\"\n"
                + "category: \"topics\"\n"
                + "source_fingerprint: " + MarkdownUtils.yamlString(fingerprint) + "\n"
                + "---\n\n" + markdown;
    }

    /**
     * 写文件，自动创建父目录。
     */
    private void writeFile(Path path, String content) {
        try {
            Files.createDirectories(path.getParent());
            Files.writeString(path, content == null ? "" : content);
            log.debug("写入主题页: path={}, chars={}", path, content == null ? 0 : content.length());
        } catch (IOException ex) {
            throw new IllegalStateException("写入主题页失败: " + path, ex);
        }
    }

    /**
     * 主题页规格定义。
     */
    private record TopicSpec(String title, String description) {
        String slug() {
            return title.replaceAll("[\\\\/:*?\"<>|\\s]+", "_");
        }
    }
}
