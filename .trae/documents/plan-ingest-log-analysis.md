# POST /api/wiki/ingest 日志大量打印原因分析

## 一、总结

调用 `POST /api/wiki/ingest` 时日志大量打印的根因是**三重叠加效应**：
1. **LLM 调用失败触发重试链**：7 份 PDF 的 LLM 编译全部或部分失败，每次失败产生 3 次尝试 × 多条日志 = 单个 PDF 失败约 10 条日志
2. **Java 21 虚拟线程并行编译**：7 份 PDF 同时编译，日志交错输出，视觉上显得"密集"
3. **DEBUG 日志级别开启**：`application.yml` 中 `com.tudou.agent.wiki: DEBUG`，所有 DEBUG 日志（文件写入、PDF 页抽取、检索结果等）全部输出

此外，日志中暴露了两个代码层面的问题：
- `error=null`：异常日志只打印 `ex.getMessage()`，不打印 `ex.getCause()`，导致根因丢失
- `elapsedMs=179397` 超过 `timeoutSec=90`：`Future.get(90, SECONDS)` 应在 90s 超时，但实际耗时 179s，说明超时机制可能未生效或存在其他延迟因素

---

## 二、日志量量化分析

### 2.1 摄取全链路日志语句统计

| 服务 | 日志语句数 | 说明 |
|---|---|---|
| WikiGeneratorService | 37 | 编译器，含 LLM 调用重试/降级/分块/合并，日志最密集 |
| WikiIndexService | 27 | 索引服务，含删除/扫描/切块/写入/检索 |
| StandardDocumentLoader | 7 | PDF 加载，每页一条 DEBUG |
| WikiIngestService | 6 | 编排服务 |
| **合计** | **77** | 摄取链路涉及的日志输出点 |

### 2.2 单次失败 PDF 的日志行数估算

以 part=7（LLM 全部失败 → 降级抽取式）为例，单个 PDF 产生的日志链：

```
# generateSourcePage 入口
1. DEBUG  调用 LLM 编译来源页(单块): part=7, promptChars=...        ← DEBUG 级别

# callLlmWithTimeoutAndRetry 内部（3 次尝试）
2. WARN   LLM 返回空内容/超时/异常, task=来源页单块 part=7, attempt=1/3  ← 第1次失败
3. INFO   LLM 调用将重试: task=..., nextAttempt=2/3, backoffMs=3000    ← 重试计划
4. WARN   LLM 返回空内容/超时/异常, task=来源页单块 part=7, attempt=2/3  ← 第2次失败
5. INFO   LLM 调用将重试: task=..., nextAttempt=3/3, backoffMs=6000    ← 重试计划
6. WARN   LLM 返回空内容/超时/异常, task=来源页单块 part=7, attempt=3/3  ← 第3次失败
7. ERROR  LLM 调用全部失败，将降级: task=来源页单块 part=7, attempts=3  ← 最终失败

# 降级链
8. WARN   LLM 返回空内容，降级为抽取式: fileName=...part7...pdf       ← 降级触发
9. INFO   抽取式来源页: part=7, extractedLines=60                     ← 抽取执行

# 写入
10. DEBUG 写入 Wiki 文件: path=...part7_资源数据.md, chars=2052       ← DEBUG 级别
11. INFO  来源页编译完成: part=7, fileName=..., elapsedMs=738639       ← 完成汇总
```

**单个失败 PDF ≈ 11 条日志**（含 3 条 DEBUG）。

### 2.3 全量摄取的日志总量估算

| 来源 | 日志行数 | 说明 |
|---|---|---|
| PDF 加载（7 份） | ~14 INFO + ~100 DEBUG | 每份 2 INFO + 每页 1 DEBUG |
| LLM 编译失败（7 份 × 3 次） | ~70 WARN/ERROR/INFO | 7 × 10 条重试+降级链 |
| 分块编译（如 part=3 有 2 chunk） | ~25 额外 | 每个 chunk 独立重试链 + 合并 |
| 主题页编译（3 个） | ~15 | 每个 5 条 |
| 索引/规则/日志文件 | ~5 | INDEX.md/AGENTS.md/log.md |
| Wiki 索引到 Milvus | ~15 | 删除/扫描/切块/写入 |
| 摄取编排 | ~4 | 开始/完成 |
| **合计** | **~150-200 条** | 含 ~50 条 DEBUG |

### 2.4 日志密集的核心机制

#### 机制 1：重试链放大（3 倍）

`callLlmWithTimeoutAndRetry` 对每次 LLM 调用执行最多 3 次尝试（`maxRetries=2`）：

```
每次尝试失败 → 1 条 WARN
每次重试前   → 1 条 INFO
全部失败     → 1 条 ERROR
```

单个 LLM 调用任务最差情况：3 WARN + 2 INFO + 1 ERROR = **6 条日志**。

#### 机制 2：并行编译交错（7 倍）

`parallelSourcePageEnabled=true` 时，7 份 PDF 使用虚拟线程并行编译（[WikiGeneratorService.java:161](file:///e:/project/agent/wiki/src/main/java/com/tudou/agent/wiki/service/WikiGeneratorService.java#L161) `Executors.newVirtualThreadPerTaskExecutor()`）。7 个线程的日志交错输出，日志中可见 `[virtual-126]`、`[virtual-136]` 等不同虚拟线程 ID，视觉上显得非常密集。

#### 机制 3：分块编译叠加

大 PDF 文本超过 `llmChunkSize=12000` 时按页切分为多个 chunk（[WikiGeneratorService.java:333](file:///e:/project/agent/wiki/src/main/java/com/tudou/agent/wiki/service/WikiGeneratorService.java#L333) `splitIntoChunksByPage`）。每个 chunk 是独立的 LLM 调用，有独立的重试链。日志中 `part=3 chunk=2/2` 说明 part=3 被切成了 2 块，日志量翻倍。之后还有一次合并 LLM 调用，又是一组重试链。

#### 机制 4：DEBUG 级别全开

`application.yml` 配置：
```yaml
logging:
  level:
    com.tudou.agent.wiki: ${QUALITY_LOG_LEVEL:DEBUG}
```

DEBUG 级别会输出：
- `调用 LLM 编译来源页(单块): part=7, promptChars=...`（每次 LLM 调用前）
- `写入 Wiki 文件: path=..., chars=...`（每次文件写入）
- `PDF 页文本抽取: fileName=..., page=..., textLength=..., metadata=...`（每页 PDF）
- `向量写入批次完成: batchIndex=..., batchSize=..., cumulative=...`（每批向量写入）

这些 DEBUG 日志在 INFO 级别下不会输出，但当前配置下全部打印。

---

## 三、LLM 调用失败的根因分析

### 3.1 日志中的两种失败模式

#### 模式 A：LLM 返回空内容（part=7）

```
ERROR  LLM 调用全部失败，将降级: task=来源页单块 part=7, attempts=3, lastError=null
WARN   LLM 返回空内容，降级为抽取式: fileName=...part7...pdf
```

**关键线索**：`lastError=null`

查看代码 [WikiGeneratorService.java:425-426](file:///e:/project/agent/wiki/src/main/java/com/tudou/agent/wiki/service/WikiGeneratorService.java#L425)：
```java
log.error("LLM 调用全部失败，将降级: task={}, attempts={}, lastError={}",
        taskTag, attempts, lastEx == null ? "none" : lastEx.getMessage());
```

`lastError=null` 意味着 `lastEx.getMessage()` 返回 null。这发生在以下情况：
- **TimeoutException 无消息**：`future.get(90, SECONDS)` 超时抛出的 `TimeoutException` 默认无 message
- **ExecutionException 包装的 cause 无消息**：底层 HTTP 异常被包装后 `getMessage()` 可能为 null

而如果是"LLM 返回空内容"（content == null 或 isBlank），`lastEx` 会被设为 `new IllegalStateException("LLM returned blank content")`，其 `getMessage()` 不为 null。因此 **`lastError=null` 说明最后一次尝试是超时或异常，不是空内容**。

#### 模式 B：LLM 调用异常（part=3 chunk=2/2）

```
WARN  LLM 调用异常: task=来源页分块 part=3 chunk=2/2, attempt=1/3, elapsedMs=179397, error=null
INFO  LLM 调用将重试: task=来源页分块 part=3 chunk=2/2, nextAttempt=2/3, backoffMs=3000
```

**关键线索 1**：`error=null`

代码 [WikiGeneratorService.java:409-410](file:///e:/project/agent/wiki/src/main/java/com/tudou/agent/wiki/service/WikiGeneratorService.java#L409)：
```java
} catch (ExecutionException | InterruptedException ex) {
    sw.stop();
    lastEx = ex;
    log.warn("LLM 调用异常: ..., error={}", ..., ex.getMessage());
}
```

`ex.getMessage()` 为 null。对于 `ExecutionException`，其 message 通常是其 cause 的 toString()，如果 cause 是 `NullPointerException` 或无消息的 `IOException`，则 `getMessage()` 返回 null。**代码只打印了 `getMessage()`，没有打印 `getCause()` 或堆栈，导致真实异常信息完全丢失**。

**关键线索 2**：`elapsedMs=179397`（~3 分钟）超过了 `timeoutSec=90`

`future.get(90, TimeUnit.SECONDS)` 应在 90 秒后抛出 `TimeoutException`，但这里抛出的是 `ExecutionException`（走了 `catch (ExecutionException | InterruptedException)` 分支），且耗时 179 秒。这说明**底层任务在 179 秒时自行抛出异常完成了，而非被 90 秒超时中断**。

可能原因：
- Spring AI OpenAI 客户端内部使用 HTTP 客户端（RestClient），其默认读超时可能 > 90 秒
- 模型网关 `https://ai2-api.i-tudou.com/v1` 响应缓慢，HTTP 层在 179 秒后才返回错误
- `future.get(90, SECONDS)` 的超时只放弃等待结果，不会中断底层 HTTP 线程，因此如果 HTTP 在 179 秒返回错误，`ExecutionException` 会覆盖 `TimeoutException`（任务在超时窗口外完成）

### 3.2 part=7 总耗时 738639ms（~12.3 分钟）分析

```
INFO  来源页编译完成: part=7, ..., elapsedMs=738639
```

738639ms ≈ 12.3 分钟。3 次尝试 + 2 次退避的理论时间：
- 3 × 90s（超时）= 270s
- 退避：3s + 6s = 9s
- 抽取式降级：< 1s
- **理论：~280s ≈ 4.7 分钟**

实际 12.3 分钟远超理论值。结合 part=3 的 `elapsedMs=179397`（单次尝试 3 分钟），推测 **每次 LLM 尝试实际耗时 ~3-4 分钟而非 90 秒**，说明 `Future.get(90, SECONDS)` 的超时没有按预期工作，底层 HTTP 调用在 3-4 分钟后才抛出异常。

3 × 180s + 9s + 1s ≈ 550s ≈ 9.2 分钟，加上虚拟线程调度开销和 GC，接近 12.3 分钟。

---

## 四、代码问题定位

### 问题 1：异常日志不打印根因（error=null）

**位置**：[WikiGeneratorService.java:404-410](file:///e:/project/agent/wiki/src/main/java/com/tudou/agent/wiki/service/WikiGeneratorService.java#L404)

```java
} catch (TimeoutException ex) {
    log.warn("LLM 调用超时: ..., error={}", ..., ex.getMessage());        // TimeoutException.getMessage() 常为 null
} catch (ExecutionException | InterruptedException ex) {
    log.warn("LLM 调用异常: ..., error={}", ..., ex.getMessage());        // ExecutionException.getMessage() 常为 null
}
```

`ex.getMessage()` 对 `TimeoutException` 和 `ExecutionException` 经常返回 null。真实异常信息在 `ex.getCause()` 中。当前代码丢失了根因，导致无法判断是网络超时、HTTP 4xx/5xx、还是模型返回格式错误。

### 问题 2：超时机制可能未生效

**位置**：[WikiGeneratorService.java:388-390](file:///e:/project/agent/wiki/src/main/java/com/tudou/agent/wiki/service/WikiGeneratorService.java#L388)

```java
try (ExecutorService exec = Executors.newVirtualThreadPerTaskExecutor()) {
    Future<String> future = exec.submit(() -> chatClient.prompt().user(prompt).call().content());
    String content = future.get(timeoutSec, TimeUnit.SECONDS);
```

`future.get(90, SECONDS)` 在 90 秒后应抛出 `TimeoutException`，但日志显示 `ExecutionException` 在 179 秒时才触发。说明底层 HTTP 调用在 179 秒时自行失败（返回错误），早于 Java 超时检查生效的窗口。或者存在虚拟线程与 Future 超时的兼容性问题。

**根因推测**：Spring AI OpenAI 客户端未配置 HTTP 读超时，使用默认超时（可能很长或无限制），导致 LLM 网关响应缓慢时 HTTP 调用长时间阻塞。

### 问题 3：无 HTTP 客户端超时配置

`application.yml` 中 `spring.ai.openai` 仅配置了 `api-key`、`base-url`、`model`、`temperature`，**未配置任何 HTTP 连接/读超时**。Spring AI 的 RestClient 默认无超时或超时很长，导致 LLM 网关响应慢时请求长时间挂起。

### 问题 4：重试策略过于激进

`maxRetries=2`（共 3 次尝试）+ 指数退避（3s, 6s），在 LLM 网关持续不可用时，每个 PDF 要等 3 轮超时才降级，7 份 PDF 并行也要等最慢的一份完成。总等待时间可达 12+ 分钟。

---

## 五、改进建议

### 建议 1：修复异常日志，打印完整根因（高优先级）

**文件**：`WikiGeneratorService.java`

将 `catch` 块中的 `ex.getMessage()` 改为打印完整异常链：

```java
} catch (TimeoutException ex) {
    sw.stop();
    lastEx = ex;
    log.warn("LLM 调用超时: task={}, attempt={}/{}, timeoutSec={}, elapsedMs={}",
            taskTag, attempt, attempts, timeoutSec, sw.getTotalTimeMillis(), ex);
} catch (ExecutionException | InterruptedException ex) {
    sw.stop();
    lastEx = ex;
    log.warn("LLM 调用异常: task={}, attempt={}/{}, elapsedMs={}, error={}",
            taskTag, attempt, attempts, sw.getTotalTimeMillis(),
            ex.getCause() != null ? ex.getCause().toString() : ex.toString(), ex);
}
```

将 `lastError` 日志也改为打印完整异常：

```java
log.error("LLM 调用全部失败，将降级: task={}, attempts={}, lastError={}",
        taskTag, attempts,
        lastEx == null ? "none" : (lastEx.getCause() != null ? lastEx.getCause().toString() : lastEx.toString()),
        lastEx);
```

### 建议 2：添加 Spring AI HTTP 客户端超时配置（高优先级）

**文件**：`application.yml`

在 `spring.ai.openai` 下添加 HTTP 超时配置（如果 Spring AI 2.0 支持），或在 `AiClientConfig` 中通过 `RestClient.Builder` 定制超时：

```yaml
spring:
  ai:
    openai:
      # ... 现有配置 ...
      # 待确认：Spring AI 2.0 是否支持以下配置项
      read-timeout: 60s
      connect-timeout: 10s
```

如果 Spring AI 2.0 不直接支持超时配置，则在 `AiClientConfig` 中定制 `RestClient.Builder`。

### 建议 3：生产环境调低日志级别（中优先级）

**文件**：`application.yml`

将 `com.tudou.agent.wiki` 从 `DEBUG` 调为 `INFO`，消除文件写入、PDF 页抽取、向量写入批次等 DEBUG 日志：

```yaml
logging:
  level:
    com.tudou.agent.wiki: ${QUALITY_LOG_LEVEL:INFO}
```

可减少约 30-40% 的日志量。

### 建议 4：减少重试次数（中优先级）

**文件**：`application.yml` 或 `QualityWikiProperties`

将 `llm-max-retries` 从 2 调为 1（共 2 次尝试），在 LLM 网关持续不可用时更快降级：

```yaml
quality:
  wiki:
    llm-max-retries: 1
    llm-call-timeout-seconds: 60
```

### 建议 5：合并重试日志（低优先级）

**文件**：`WikiGeneratorService.java`

将每次尝试的 WARN + 重试 INFO 合并为单条日志，减少日志行数。或在重试日志中只打印一条汇总。

---

## 六、验证步骤

1. **应用建议 1 后**：重新调用 `POST /api/wiki/ingest`，检查日志中 `error=null` 是否变为完整异常信息（如 `org.springframework.web.client.ResourceAccessException: I/O error on POST request...`）
2. **应用建议 2 后**：检查 LLM 调用是否在配置的超时时间内失败（如 60s），而非 179s
3. **应用建议 3 后**：对比日志行数，确认 DEBUG 日志已消除
4. **应用建议 4 后**：检查单个 PDF 的降级时间是否从 ~12 分钟降至 ~2 分钟
5. **检查 LLM 网关**：确认 `https://ai2-api.i-tudou.com/v1` 是否可达、模型 `gpt-5.4` 是否有效、API Key 是否正确，从根本上消除 LLM 失败

---

## 七、假设与决策

- 假设 LLM 网关 `ai2-api.i-tudou.com` 可达但响应缓慢或返回空内容，导致所有 PDF 编译失败并降级
- 假设 Spring AI 2.0 的 OpenAI 客户端使用 `RestClient`，默认无读超时或超时较长
- 决策：优先修复异常日志（建议 1）和 HTTP 超时（建议 2），这两个是诊断和解决问题的前提；日志级别（建议 3）和重试次数（建议 4）为优化项
- 本计划仅为分析文档，不包含代码修改；如需实施改进，请确认后进入执行模式
