package com.tudou.agent.wiki.service;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

import com.tudou.agent.wiki.config.QualityWikiProperties;
import com.tudou.agent.wiki.util.MarkdownUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.stereotype.Service;
import org.springframework.util.StopWatch;

/**
 * 全文总结服务。
 *
 * <p>遍历全部已编译的 Wiki 页面做归纳总结。对应原 LlamaIndex 系统的
 * {@code summary_engine}（SummaryIndex + tree_summarize）。</p>
 *
 * <p>Wiki 页面已是结构化摘要，上下文比原始 PDF 更紧凑，单次 LLM 调用通常足够；
 * 内容过多时按部分分批归纳再合并。</p>
 */
@Service
public class SummaryService {

    private static final Logger log = LoggerFactory.getLogger(SummaryService.class);

    /**
     * 单次 LLM 总结允许的最大上下文字符数，超出时分批处理。
     */
    private static final int MAX_CONTEXT_CHARS = 24000;

    private final ChatClient chatClient;
    private final QualityWikiProperties properties;

    public SummaryService(ChatClient chatClient, QualityWikiProperties properties) {
        this.chatClient = chatClient;
        this.properties = properties;
    }

    /**
     * 全文总结：读取全部 Wiki 页面 → 拼装上下文 → LLM 归纳。
     *
     * @param question 总结指令，例如"总结时空数据规范核心内容"。
     * @return 归纳文本。
     */
    public String summarize(String question) {
        log.info("全文总结开始: question={}", preview(question));
        StopWatch stopWatch = new StopWatch("wiki-summary");
        stopWatch.start();

        Path wikiDir = properties.getWikiDir().toAbsolutePath().normalize();
        List<String> pageBodies = readAllWikiBodies(wikiDir);
        if (pageBodies.isEmpty()) {
            stopWatch.stop();
            log.warn("没有 Wiki 页面可总结，请先执行摄取");
            return "当前没有已编译的 Wiki 知识页面，请先执行 Wiki 摄取后再总结。";
        }

        String fullContext = String.join("\n\n---\n\n", pageBodies);
        log.info("读取 Wiki 页面: count={}, totalChars={}", pageBodies.size(), fullContext.length());

        String answer;
        if (fullContext.length() <= MAX_CONTEXT_CHARS) {
            // 单次足够：直接调用 LLM 总结。
            answer = summarizeOnce(question, fullContext);
        } else {
            // 超长：分批归纳再合并。
            log.info("上下文超长，分批总结: totalChars={}, threshold={}",
                    fullContext.length(), MAX_CONTEXT_CHARS);
            answer = summarizeInBatches(question, pageBodies);
        }

        stopWatch.stop();
        log.info("全文总结完成: answerChars={}, elapsedMs={}",
                answer.length(), stopWatch.getTotalTimeMillis());
        return answer;
    }

    /**
     * 读取全部 Wiki Markdown 正文（去除 frontmatter，排除 INDEX/log/AGENTS）。
     */
    private List<String> readAllWikiBodies(Path wikiDir) {
        List<String> bodies = new ArrayList<>();
        try (Stream<Path> walk = Files.walk(wikiDir)) {
            walk.filter(Files::isRegularFile)
                    .filter(p -> p.getFileName().toString().toLowerCase().endsWith(".md"))
                    .filter(p -> !isMetaFile(p.getFileName().toString()))
                    .forEach(p -> {
                        try {
                            String content = Files.readString(p);
                            String body = MarkdownUtils.stripFrontMatter(content);
                            if (!body.isBlank()) {
                                bodies.add("### " + MarkdownUtils.title(content, p.getFileName().toString()) + "\n" + body);
                            }
                        } catch (IOException ex) {
                            log.warn("读取 Wiki 页面失败，跳过: file={}, error={}", p, ex.getMessage());
                        }
                    });
        } catch (IOException ex) {
            throw new IllegalStateException("扫描 Wiki 目录失败: " + wikiDir, ex);
        }
        return bodies;
    }

    /**
     * 单次 LLM 总结。
     */
    private String summarizeOnce(String question, String context) {
        String prompt = """
                你是实景三维质检规范知识库助手。请根据下方「Wiki 知识库内容」做归纳总结。

                ## 要求
                1. 总结必须基于内容，不得编造。
                2. 按主题/部分组织，突出核心规定、质量要求、字段规范等要点。
                3. 语言简洁，适合质检业务人员快速了解规范全貌。

                ## Wiki 知识库内容
                %s

                ## 总结指令
                %s
                """.formatted(context, question);
        StopWatch sw = new StopWatch("llm-summary");
        sw.start();
        String answer = chatClient.prompt().user(prompt).call().content();
        sw.stop();
        log.info("LLM 总结完成: elapsedMs={}", sw.getTotalTimeMillis());
        return answer == null ? "" : answer;
    }

    /**
     * 分批总结：按字符阈值切分为多批，各批归纳后合并。
     */
    private String summarizeInBatches(String question, List<String> pageBodies) {
        List<String> batches = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        for (String body : pageBodies) {
            if (current.length() + body.length() > MAX_CONTEXT_CHARS && current.length() > 0) {
                batches.add(current.toString());
                current = new StringBuilder();
            }
            current.append(body).append("\n\n---\n\n");
        }
        if (current.length() > 0) {
            batches.add(current.toString());
        }
        log.info("分批总结: batchCount={}", batches.size());

        List<String> partialSummaries = new ArrayList<>();
        for (int i = 0; i < batches.size(); i++) {
            log.info("总结批次 {}/{}", i + 1, batches.size());
            partialSummaries.add(summarizeOnce(question + "（第" + (i + 1) + "批）", batches.get(i)));
        }

        // 合并各批摘要。
        if (partialSummaries.size() == 1) {
            return partialSummaries.get(0);
        }
        String merged = String.join("\n\n", partialSummaries);
        return summarizeOnce("请把以下分批总结合并为一份连贯的全局总结：" + question, merged);
    }

    private boolean isMetaFile(String fileName) {
        return "INDEX.md".equalsIgnoreCase(fileName)
                || "log.md".equalsIgnoreCase(fileName)
                || "AGENTS.md".equalsIgnoreCase(fileName);
    }

    private String preview(String text) {
        if (text == null) {
            return "";
        }
        String compact = text.replaceAll("\\s+", " ").trim();
        return compact.length() <= 100 ? compact : compact.substring(0, 100) + "...";
    }
}
