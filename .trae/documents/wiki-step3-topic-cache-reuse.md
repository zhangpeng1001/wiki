# Wiki 摄取 Step 3 主题页生成 缓存复用缺失修复方案

> 用户问题：Step 3 `generateTopics` 调用后，Step 4 `generateIndex` 是否会重复执行？Step 1/2 都有"已生成就不重新生成"校验，Step 3 为什么没有？

## 一、问题回答（直接结论）

**用户判断完全正确**。Step 4 单独调用 `generateIndex()` 端点时，会重复执行 Step 3 的全部 LLM 调用。

### 四步缓存机制对比（基于源码）

| 步骤 | Service 方法 | 缓存键 | 缓存检查逻辑 | 复用结果 |
|------|------------|--------|-------------|---------|
| Step 1 PDF 解析 | [PdfParseService.parseAll](file:///e:/project/agent/wiki/src/main/java/com/tudou/agent/wiki/service/PdfParseService.java#L69) (forceReparse) | PDF 文件 SHA-256 | [行 132-144](file:///e:/project/agent/wiki/src/main/java/com/tudou/agent/wiki/service/PdfParseService.java#L132-L144) 检查 `storage/parsed-cache/<sha256>.json` 存在且 SHA-256 一致 | ✅ 命中则跳过 PDF 解析，直接读 JSON |
| Step 2 来源页编译 | [SourcePageCompileService.compileAll](file:///e:/project/agent/wiki/src/main/java/com/tudou/agent/wiki/service/SourcePageCompileService.java#L62) (rebuild) | frontmatter `source_sha256` 字段 | [行 164-180](file:///e:/project/agent/wiki/src/main/java/com/tudou/agent/wiki/service/SourcePageCompileService.java#L164-L180) 读取现有 `sources/<slug>.md` 比对 SHA-256 | ✅ 命中则跳过 LLM 编译，直接读现有文件 |
| **Step 3 主题页生成** | [TopicPageGenerateService.generateAll](file:///e:/project/agent/wiki/src/main/java/com/tudou/agent/wiki/service/TopicPageGenerateService.java#L58) (sourcePages) | **无** | **无**（`generateOne` 行 87-104 直接调用 LLM 并覆盖写文件） | ❌ **每次都重新调用 LLM** |
| Step 4 索引生成 | [WikiIndexGenerateService.generateAll](file:///e:/project/agent/wiki/src/main/java/com/tudou/agent/wiki/service/WikiIndexGenerateService.java#L65) | 不需要 | 直接覆盖写 INDEX/AGENTS + 追加 log | N/A（纯字符串拼接，无 LLM 调用，本就该每次重新生成） |

### 重复执行的具体路径

[WikiController.generateIndex()](file:///e:/project/agent/wiki/src/main/java/com/tudou/agent/wiki/controller/WikiController.java#L168-L188) 行 172-174：

```java
PdfParseService.ParseAllResult parseResult = pdfParseService.parseAll(false);          // Step 1 命中缓存 ✅
var sourcePages = sourcePageCompileService.compileAll(parseResult.documents(), false); // Step 2 命中 SHA-256 复用 ✅
var topicPages = topicPageGenerateService.generateAll(sourcePages);                     // ⚠️ 又重新调用 LLM 生成 3 个主题页
```

影响：
- 用户先点 Step 3 → LLM 被调用 3 次（3 个主题 × 1 次调用）
- 用户再点 Step 4 → LLM 又被调用 3 次（重复浪费）
- 一键摄取（[WikiIngestOrchestratorService](file:///e:/project/agent/wiki/src/main/java/com/tudou/agent/wiki/service/WikiIngestOrchestratorService.java#L112)）没此问题：Step 3 结果以变量 `topicPages` 传递给 Step 4，没有重复调用

### 为什么 Step 3 没有缓存？

**设计遗漏，不是有意为之**。原因分析：
- Step 1 缓存键天然存在：PDF 文件本身有 SHA-256
- Step 2 缓存键也天然存在：单个 PDF 的 SHA-256 可写入来源页 frontmatter
- Step 3 主题页是**多个来源页综合**产物，没有单一来源 SHA-256 可借用，需要**显式构造指纹**（如把所有来源页的 SHA-256 排序拼接后哈希），代码作者未实现此逻辑

## 二、修复方案

为 Step 3 增加与 Step 2 一致风格的缓存复用：用"来源页指纹"作为缓存键。

### 改动 1：[TopicPageGenerateService.java](file:///e:/project/agent/wiki/src/main/java/com/tudou/agent/wiki/service/TopicPageGenerateService.java)

**1.1 `generateAll` 方法增加 `boolean rebuild` 参数**

```java
public List<WikiPage> generateAll(List<WikiPage> sourcePages, boolean rebuild) {
    // ... 原逻辑不变，循环里改成 generateOne(topic, sourcePages, wikiDir, rebuild)
}
```

**1.2 `generateOne` 增加缓存检查**

非 rebuild 模式下，若现有 `topics/<slug>.md` 的 frontmatter `source_fingerprint` 与当前计算的指纹一致，跳过 LLM 调用，直接读现有文件。

```java
private WikiPage generateOne(TopicSpec topic, List<WikiPage> sourcePages, Path wikiDir, boolean rebuild) {
    String slug = topic.slug();
    Path relativePath = Path.of("topics", slug + ".md");
    Path absolutePath = wikiDir.resolve(relativePath);
    String fingerprint = computeSourceFingerprint(sourcePages);  // 新增

    // 缓存检查：非 rebuild 时比对 frontmatter 的 source_fingerprint
    if (!rebuild && Files.exists(absolutePath)) {
        try {
            String existing = Files.readString(absolutePath);
            String existingFp = extractField(existing, "source_fingerprint");
            if (fingerprint.equals(existingFp)) {
                log.info("主题页来源指纹一致，跳过 LLM 生成: topic={}", topic.title());
                return new WikiPage("topics/" + slug, topic.title(), "topics",
                        relativePath, absolutePath, existing, null, null);
            }
        } catch (IOException ex) {
            log.warn("读取现有主题页失败，将重新生成: file={}, error={}", absolutePath, ex.getMessage());
        }
    }

    // LLM 生成（原逻辑）
    String markdown = generateTopicPageByLlm(topic, sourcePages);
    markdown = ensureTopicFrontmatter(markdown, topic, fingerprint);  // frontmatter 写入指纹
    writeFile(absolutePath, markdown);
    return new WikiPage("topics/" + slug, topic.title(), "topics",
            relativePath, absolutePath, markdown, null, null);
}
```

**1.3 新增指纹计算方法**

```java
/**
 * 计算来源页指纹：所有来源页 SHA-256 排序后拼接的 SHA-256。
 * 任一来源页变化（PDF 替换/重编译），指纹变化，主题页缓存失效。
 */
private String computeSourceFingerprint(List<WikiPage> sourcePages) {
    List<String> shas = sourcePages.stream()
            .map(p -> MarkdownUtils.sourceFileSha256(p.content()))  // 复用 frontmatter 提取
            .filter(Objects::nonNull)
            .sorted()
            .toList();
    return HashUtils.sha256(String.join("|", shas));
}
```

> 注：`WikiPage.content()` 已存有来源页完整 Markdown（含 frontmatter），可直接提取 `source_sha256` 字段。需要在 [MarkdownUtils](file:///e:/project/agent/wiki/src/main/java/com/tudou/agent/wiki/util/MarkdownUtils.java) 增加对应的提取方法（见改动 2）。

**1.4 `ensureTopicFrontmatter` 写入 `source_fingerprint` 字段**

```java
private String ensureTopicFrontmatter(String markdown, TopicSpec topic, String fingerprint) {
    // 原逻辑 + 在 frontmatter 中增加 source_fingerprint: "<fingerprint>"
}
```

**1.5 新增通用 frontmatter 字段提取方法**（或复用 [SourcePageCompileService.extractSourceSha256](file:///e:/project/agent/wiki/src/main/java/com/tudou/agent/wiki/service/SourcePageCompileService.java#L379-L387) 的正则模式）

### 改动 2：[MarkdownUtils.java](file:///e:/project/agent/wiki/src/main/java/com/tudou/agent/wiki/util/MarkdownUtils.java)

新增提取 `source_sha256` 与 `source_fingerprint` 字段的方法（参考 [行 18 SOURCE_PATTERN](file:///e:/project/agent/wiki/src/main/java/com/tudou/agent/wiki/util/MarkdownUtils.java#L18) 已有 `source_file` 提取模式）：

```java
private static final Pattern SOURCE_SHA256_PATTERN = Pattern.compile("(?m)^source_sha256:\\s*[\"']?(.+?)[\"']?\\s*$");
private static final Pattern SOURCE_FINGERPRINT_PATTERN = Pattern.compile("(?m)^source_fingerprint:\\s*[\"']?(.+?)[\"']?\\s*$");

public static String sourceFileSha256(String markdown) { /* 提取 source_sha256 */ }
public static String sourceFingerprint(String markdown) { /* 提取 source_fingerprint */ }
```

> 决策：将字段提取统一收敛到 `MarkdownUtils`，而不是各 Service 重复正则。同时把 `SourcePageCompileService.extractSourceSha256` 改为调用 `MarkdownUtils.sourceFileSha256`，消除重复代码。

### 改动 3：[WikiController.java](file:///e:/project/agent/wiki/src/main/java/com/tudou/agent/wiki/controller/WikiController.java)

**3.1 Step 3 端点 `generateTopics` 增加 `rebuild` 参数**（行 141-160）：

```java
@PostMapping("/ingest/generate-topics")
public IngestStepResult generateTopics(@RequestParam(defaultValue = "false") boolean rebuild) {
    PdfParseService.ParseAllResult parseResult = pdfParseService.parseAll(false);
    var sourcePages = sourcePageCompileService.compileAll(parseResult.documents(), false);
    var topicPages = topicPageGenerateService.generateAll(sourcePages, rebuild);  // 传 rebuild
    // ...
}
```

**3.2 Step 4 端点 `generateIndex` 调用 Step 3 时传 `false`**（行 174）：

```java
var topicPages = topicPageGenerateService.generateAll(sourcePages, false);  // 命中缓存复用
```

### 改动 4：[WikiIngestOrchestratorService.java](file:///e:/project/agent/wiki/src/main/java/com/tudou/agent/wiki/service/WikiIngestOrchestratorService.java)

Step 3 调用处（行 112）传入 `rebuild`：

```java
topicPages = topicPageGenerateService.generateAll(sourcePages, rebuild);
```

### 改动 5：前端 [index.html](file:///e:/project/agent/wiki/src/main/resources/static/index.html) + [app.js](file:///e:/project/agent/wiki/src/main/resources/static/app.js)

Step 3 卡片增加「强制重新生成」复选框（与 Step 1/2 风格一致）：

```html
<div class="form-row">
  <label class="inline-label"><input id="s3-rebuild" type="checkbox" /> 强制重新生成</label>
  <button class="btn btn-primary btn-sm" onclick="runStep(3)">执行 Step 3</button>
</div>
```

app.js `runStep(3)` 分支：

```javascript
} else if (step === 3) {
  const rebuild = document.getElementById('s3-rebuild').checked;
  url = '/api/wiki/ingest/generate-topics?rebuild=' + rebuild;
  loadingText = 'LLM 生成主题页中...';
}
```

## 三、假设与决策

1. **缓存键设计**：用「所有来源页 SHA-256 排序拼接后再 SHA-256」作为主题页指纹。决策依据：任一来源页变化（PDF 替换、强制重编译）→ 指纹变 → 主题页缓存失效；来源页无变化 → 指纹稳定 → 跳过 LLM 重新生成。
2. **不引入"主题页 frontmatter source_sha256"**：主题页不是单一 PDF 的产物，命名用 `source_fingerprint` 更准确。
3. **Step 4 不加缓存**：Step 4 是元信息（INDEX/AGENTS/log）生成，纯字符串拼接无 LLM 调用，每次生成成本极低，本就该每次都重新生成最新目录。
4. **`extractSourceSha256` 重构**：把 SourcePageCompileService 里的正则提取收敛到 MarkdownUtils，消除重复，与已有 `sourceFile` 提取风格一致。
5. **不修改 PdfParseService 和 SourcePageCompileService**：它们的缓存机制已经正确，本次只补齐 Step 3。

## 四、验证步骤

1. **编译验证**：`mvn clean compile` 通过
2. **场景 1 - 分步执行无重复**：
   - 启动应用 → 调 Step 1 → Step 2 → Step 3（首次，LLM 被调用生成 3 个主题页，日志显示 cacheMiss）
   - 调 Step 4 → 日志应显示 "主题页来源指纹一致，跳过 LLM 生成" 3 次（不调用 LLM）
   - 最终 INDEX.md 中主题页链接正常
3. **场景 2 - 强制重建生效**：
   - 调 Step 3 勾选「强制重新生成」→ 日志显示 LLM 被调用 3 次，主题页 frontmatter 的 `source_fingerprint` 与之前一致（因 PDF 未变）但文件被重新写入
4. **场景 3 - PDF 替换后缓存失效**：
   - 替换 standard/ 下某份 PDF → 调 Step 1（SHA-256 变化，新缓存）→ Step 2（SHA-256 不匹配，重新编译）→ Step 3（来源页指纹变化，重新生成主题页）
5. **场景 4 - 一键摄取**：
   - 调 `POST /api/wiki/ingest?rebuild=false` → 4 步顺序执行，Step 3 命中缓存则跳过 LLM，否则正常生成
