package com.tudou.agent.wiki.service;

import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import com.tudou.agent.wiki.config.QualityWikiProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.stereotype.Service;
import org.springframework.util.StopWatch;

/**
 * LLM 调用通用包装服务。
 *
 * <p>封装 ChatClient 调用 + 虚拟线程超时控制 + 指数退避重试。
 * <b>全部失败时直接抛 IllegalStateException，不返回 null，不降级</b>（用户要求：
 * 系统必须依赖 LLM，LLM 报错时提示错误，不要降级使用系统级硬编码）。</p>
 *
 * <p>设计要点：</p>
 * <ul>
 *   <li>ChatClient 内部阻塞调用不响应线程中断，通过独立虚拟线程 + Future#get(timeout) 实现"放弃等待"。</li>
 *   <li>超时或异常后指数退避重试，重试耗尽抛异常。</li>
 *   <li>日志打印完整异常链而非 getMessage()（后者常为 null）。</li>
 * </ul>
 */
@Service
public class LlmCallService {

    private static final Logger log = LoggerFactory.getLogger(LlmCallService.class);

    private final ChatClient chatClient;
    private final QualityWikiProperties properties;

    public LlmCallService(ChatClient chatClient, QualityWikiProperties properties) {
        this.chatClient = chatClient;
        this.properties = properties;
    }

    /**
     * 调用 LLM 生成文本（带超时 + 重试，失败抛异常）。
     *
     * @param taskTag 日志标签，便于排查。
     * @param prompt  用户 prompt。
     * @return LLM 返回的非空内容。
     * @throws IllegalStateException 全部重试失败时抛出，包含最后一次错误信息。
     */
    public String call(String taskTag, String prompt) {
        return call(taskTag, prompt,
                properties.getLlmCallTimeoutSeconds(),
                properties.getLlmMaxRetries(),
                properties.getLlmRetryBackoffMs());
    }

    /**
     * 调用 LLM 生成文本（自定义超时倍数，带超时 + 重试，失败抛异常）。
     *
     * @param taskTag       日志标签。
     * @param prompt        用户 prompt。
     * @param timeoutSeconds 单次调用超时（秒）。
     * @return LLM 返回的非空内容。
     * @throws IllegalStateException 全部重试失败时抛出。
     */
    public String callWithTimeout(String taskTag, String prompt, int timeoutSeconds) {
        return call(taskTag, prompt,
                timeoutSeconds,
                properties.getLlmMaxRetries(),
                properties.getLlmRetryBackoffMs());
    }

    /**
     * 调用 LLM 并映射为结构化对象（带超时 + 重试，失败抛异常）。
     *
     * @param taskTag  日志标签。
     * @param prompt   用户 prompt。
     * @param clazz    目标结构化类型。
     * @return LLM 返回的结构化对象。
     * @throws IllegalStateException 全部重试失败时抛出。
     */
    public <T> T callEntity(String taskTag, String prompt, Class<T> clazz) {
        int timeoutSeconds = properties.getLlmCallTimeoutSeconds();
        int maxRetries = properties.getLlmMaxRetries();
        long backoffMs = properties.getLlmRetryBackoffMs();
        int attempts = maxRetries + 1;
        Exception lastEx = null;

        for (int attempt = 1; attempt <= attempts; attempt++) {
            StopWatch sw = new StopWatch(taskTag + "-entity-attempt-" + attempt);
            sw.start();
            try (ExecutorService exec = Executors.newVirtualThreadPerTaskExecutor()) {
                Future<T> future = exec.submit(() ->
                        chatClient.prompt().user(prompt).call().entity(clazz));
                T result = future.get(timeoutSeconds, TimeUnit.SECONDS);
                sw.stop();
                log.debug("LLM 结构化调用成功: task={}, attempt={}/{}, elapsedMs={}",
                        taskTag, attempt, attempts, sw.getTotalTimeMillis());
                return result;
            } catch (TimeoutException ex) {
                sw.stop();
                lastEx = ex;
                logWarning(taskTag, attempt, attempts, "超时", "timeoutSec=" + timeoutSeconds, ex);
            } catch (ExecutionException | InterruptedException ex) {
                sw.stop();
                lastEx = ex;
                String cause = describeCause(ex);
                logWarning(taskTag, attempt, attempts, "异常", "cause=" + cause, ex);
            }
            if (attempt < attempts) {
                sleep(backoffMs * (1L << (attempt - 1)));
            }
        }
        String lastError = lastEx == null ? "unknown"
                : (lastEx.getCause() != null
                        ? lastEx.getCause().getClass().getName() + ": " + lastEx.getCause().getMessage()
                        : lastEx.getClass().getName() + ": " + lastEx.getMessage());
        throw new IllegalStateException(
                "LLM 结构化调用全部失败（不降级）: task=" + taskTag + ", attempts=" + attempts + ", lastError=" + lastError,
                lastEx);
    }

    /**
     * 通用 LLM 调用核心实现：单线程独立虚拟线程 + 超时 + 指数退避重试。
     *
     * @param taskTag    日志标签。
     * @param prompt     用户 prompt。
     * @param timeoutSec 单次调用超时（秒）。
     * @param maxRetries 最大重试次数（0 表示只尝试 1 次）。
     * @param backoffMs  重试退避基础毫秒（指数退避）。
     * @return LLM 返回的非空内容。
     * @throws IllegalStateException 全部失败时抛出。
     */
    private String call(String taskTag, String prompt, int timeoutSec, int maxRetries, long backoffMs) {
        int attempts = maxRetries + 1;
        Exception lastEx = null;
        for (int attempt = 1; attempt <= attempts; attempt++) {
            StopWatch sw = new StopWatch(taskTag + "-attempt-" + attempt);
            sw.start();
            try (ExecutorService exec = Executors.newVirtualThreadPerTaskExecutor()) {
                Future<String> future = exec.submit(() ->
                        chatClient.prompt().user(prompt).call().content());
                String content = future.get(timeoutSec, TimeUnit.SECONDS);
                sw.stop();
                if (content == null || content.isBlank()) {
                    lastEx = new IllegalStateException("LLM 返回空内容");
                    logWarning(taskTag, attempt, attempts, "空内容", "", lastEx);
                } else {
                    log.debug("LLM 调用成功: task={}, attempt={}/{}, outputChars={}, elapsedMs={}",
                            taskTag, attempt, attempts, content.length(), sw.getTotalTimeMillis());
                    return content;
                }
            } catch (TimeoutException ex) {
                sw.stop();
                lastEx = ex;
                logWarning(taskTag, attempt, attempts, "超时", "timeoutSec=" + timeoutSec, ex);
            } catch (ExecutionException | InterruptedException ex) {
                sw.stop();
                lastEx = ex;
                String cause = describeCause(ex);
                logWarning(taskTag, attempt, attempts, "异常", "cause=" + cause, ex);
            }
            if (attempt < attempts) {
                sleep(backoffMs * (1L << (attempt - 1)));
            }
        }
        String lastError = lastEx == null ? "unknown"
                : (lastEx.getCause() != null
                        ? lastEx.getCause().getClass().getName() + ": " + lastEx.getCause().getMessage()
                        : lastEx.getClass().getName() + ": " + lastEx.getMessage());
        throw new IllegalStateException(
                "LLM 调用全部失败（不降级）: task=" + taskTag + ", attempts=" + attempts + ", lastError=" + lastError,
                lastEx);
    }

    /**
     * 打印警告日志（重试或最终失败）。
     */
    private void logWarning(String taskTag, int attempt, int attempts, String reason, String extra, Exception ex) {
        if (attempt < attempts) {
            long sleepMs = properties.getLlmRetryBackoffMs() * (1L << (attempt - 1));
            log.warn("LLM 调用{}，将重试: task={}, attempt={}/{}, {}, nextRetryMs={}",
                    reason, taskTag, attempt, attempts, extra, sleepMs, ex);
        } else {
            log.warn("LLM 调用{}（无重试）: task={}, attempt={}/{}, {}",
                    reason, taskTag, attempt, attempts, extra, ex);
        }
    }

    /**
     * 提取异常 cause 描述。
     */
    private String describeCause(Exception ex) {
        return ex.getCause() != null
                ? ex.getCause().getClass().getName() + ": " + ex.getCause().getMessage()
                : ex.getClass().getName() + ": " + ex.getMessage();
    }

    /**
     * 指数退避等待。
     */
    private void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        }
    }
}
