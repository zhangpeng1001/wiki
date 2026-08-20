# LLM Wiki 精简重构：删除 RAG + 分步摄取 + LLM 导航式问答

## 问题一回答：基于 LLM Wiki 范式是否需要 RAG？

**不需要。** 纯 LLM Wiki 范式（Karpathy）不需要 RAG（向量检索）技术。原因：

1. **核心思想是"编译一次，多次查询"**：LLM 在摄取阶段把零散 PDF 编译为结构化、互联的 Wiki Markdown（一次性成本）。查询阶段直接读取已编译的 Wiki，不再需要从原始片段检索。

2. **LLM Wiki 的"索引"是结构化的，不是向量化的**：INDEX.md（页面目录）、主题页交叉引用、frontmatter 元数据 —— 这些结构本身就是索引。LLM 通过导航这些结构找到相关知识，而非依赖向量相似度。

3. **RAG 是另一个范式**：RAG 适用于"无法把文档编译成连贯形式、必须检索原始片段"的场景。LLM Wiki 已经把片段编译成了连贯知识，RAG 的向量检索环节是冗余的。

4. **当前系统是混合体**：摄取用 LLM Wiki（编译 PDF → Markdown），但查询仍保留 RAG（把编译后的 Wiki 切块 → 嵌入 → Milvus → 相似度检索 → LLM 合成）。RAG 部分应删除，查询改为 LLM 直接导航已编译的 Wiki。

---

## 当前状态分析

### 技术栈
- Spring Boot 4.1.0 + Spring AI 2.0.0 + Java 21
- LLM: OpenAI-compatible 网关（gpt-5.4），通过 Spring AI ChatClient 调用
- 向量库: Milvus（spring-ai-milvus-store 手动配置）
- 嵌入: Qwen3-Embedding-0.6B（1024 维）

### 当前架构（三层）
1. **原始资料层**（`standard/`）：7 份 PDF 规范，只读
2. **Wiki 知识层**（`llm-wiki/`）：LLM 编译的 Markdown
   - `sources/partN_名称.md`：来源页（每份 PDF 一个）
   - `topics/*.md`：主题页（跨文档概念综合）
   - `INDEX.md`、`AGENTS.md`、`log.md`：索引/规则/日志
3. **存储层**（`storage/`）：manifest（幂等判断）

### 当前摄取流程（WikiIngestService.ingest）
1. 检查 Milvus 可达性 → 不可达直接返回错误
2. 加载全部 PDF（StandardDocumentLoader.loadAll，每次重新解析，无缓存）
3. manifest 幂等判断（SHA-256 全比对，全部一致则跳过编译）
4. LLM 编译 Wiki（WikiGeneratorService.generate）—— 有抽取式降级兜底
5. **切块 + 嵌入 + 写入 Milvus**（WikiIndexService.indexWikiPages）—— RAG
6. 写 manifest

### 当前查询流程（QueryService.ask）—— RAG
1. 向量相似度检索（WikiIndexService.similaritySearch）→ top-k Wiki chunk
2. 拼装上下文 + 调用 LLM 合成答案
3. 来源追踪（SourceTracker，从向量结果 metadata 提取）

### 问题清单
| # | 问题 | 位置 | 处理 |
|---|------|------|------|
| 1 | RAG 向量检索/嵌入/Milvus | WikiIndexService, RetrieveService, VectorStoreConfig, SourceTracker | **删除** |
| 2 | LLM 失败降级为抽取式硬编码 | WikiGeneratorService.generateSourcePageByExtraction 等 | **删除降级，改为抛错** |
| 3 | 意图识别失败默认放行 | SchemeIntentService.recognize | **改为抛错** |
| 4 | PDF 每次重新解析无缓存 | StandardDocumentLoader.loadOne | **增加 SHA-256 磁盘缓存** |
| 5 | 幂等判断是全量比对，一个 PDF 变就全重编译 | WikiManifestService.sourcesUnchanged | **改为按文档粒度复用** |
| 6 | 前端只有单一"摄取"按钮 | index.html / app.js | **改为分步摄取页面 + 一键摄取** |
| 7 | 查询走 RAG 向量检索 | QueryService | **改为 LLM 导航式（读 INDEX→选页→读页→答）** |
| 8 | 方案编排走向量检索上下文 | SchemeGeneratorService | **改为 LLM 读 Wiki 获取上下文** |
| 9 | llm-generation-enabled 开关 | QualityWikiProperties, application.yml | **删除，始终用 LLM** |

---

## 实施方案

### 总体架构（重构后）

```
standard/ (PDF 只读)
    │
    ▼  [Step 1] PdfParseService  ──► storage/parsed-cache/<sha256>.json (磁盘缓存，可复用)
    │
llm-wiki/sources/ (LLM 编译来源页)
    │  [Step 2] SourcePageCompileService
    │
llm-wiki/topics/ (LLM 主题页)
    │  [Step 3] TopicPageGenerateService
    │
llm-wiki/INDEX.md, AGENTS.md, log.md
    │  [Step 4] WikiIndexGenerateService
    │
    ▼  查询阶段
WikiQueryService: LLM 读 INDEX → 选页 → 读页 → 答案（无向量检索）
```

### 摄取分步设计（4 步 + 一键）

基于 LLM Wiki 范式的实际业务流程，将摄取拆为 4 个独立步骤，每步一个 Service 文件 + 一个 API 端点：

| 步骤 | Service 文件 | API 端点 | 输入 | 输出 | 说明 |
|------|-------------|----------|------|------|------|
| 1. PDF 文档解析 | `PdfParseService` | `POST /api/wiki/ingest/parse-pdfs` | 无（扫描 standard/） | 解析结果（页数、缓存命中/未命中） | 提取 PDF 页级文本，按 SHA-256 磁盘缓存，已解析的不重复解析 |
| 2. 来源页编译 | `SourcePageCompileService` | `POST /api/wiki/ingest/compile-sources` | 已解析文档 | 生成 sources/*.md 数量 | LLM 把每份 PDF 编译为结构化 Markdown，按文档 SHA-256 复用已编译页 |
| 3. 主题页生成 | `TopicPageGenerateService` | `POST /api/wiki/ingest/generate-topics` | 来源页 | 生成 topics/*.md 数量 | LLM 综合各来源页生成跨文档主题页 |
| 4. 索引与规则生成 | `WikiIndexGenerateService` | `POST /api/wiki/ingest/generate-index` | 全部 Wiki 页 | INDEX.md/AGENTS.md/log.md | 生成全局目录、维护规则、追加日志 |
| **一键摄取** | `WikiIngestOrchestratorService` | `POST /api/wiki/ingest` | 无 | 全部步骤结果汇总 | 按顺序执行 1→2→3→4，任一步失败即中止并返回错误 |

**关键约束**：每个 Service 只做单一功能，逻辑写在各自文件中，方便排查。LLM 调用失败直接抛异常返回错误信息，不降级。

### PDF 解析复用机制（需求 4）

```
解析 PDF 时：
1. 计算 PDF 文件 SHA-256
2. 查 storage/parsed-cache/<sha256>.json 是否存在
   - 存在且校验通过 → 直接读取缓存的页级文本，跳过 PDF 解析
   - 不存在 → 用 PagePdfDocumentReader 解析 → 写入缓存 JSON
3. 返回 StandardDocument（来自缓存或新解析）
```

- 缓存路径：`storage/parsed-cache/<sha256>.json`
- 缓存内容：`StandardDocument` 序列化（part + pages 列表，每页含 pageNumber + text）
- 删除 PDF 时对应缓存自然失效（SHA-256 不匹配）
- rebuild 模式可强制忽略缓存重新解析

### LLM 导航式问答（重构后查询流程）

```
用户提问 → WikiQueryService.ask(question):
  1. 扫描 llm-wiki/ 获取全部页面列表（pageId + title + summary + category）
  2. 【第一次 LLM 调用 - 页面选择】
     输入：问题 + 全部页面的标题/摘要列表（紧凑，token 少）
     输出：LLM 返回相关 pageId 列表（JSON 结构化输出）
     失败 → 直接抛错，返回错误信息
  3. 读取选中页面的完整 Markdown 正文
  4. 【第二次 LLM 调用 - 答案合成】
     输入：问题 + 选中页面正文
     输出：答案 + 引用的来源页面
     失败 → 直接抛错
  5. 返回 AnswerResponse（answer + sources=选中的 Wiki 页）
```

- 来源追踪：sources = LLM 选中的 Wiki 页（pageId/title/category/partNumber），不再依赖向量 score
- 无 Wiki 页时返回提示"请先执行摄取"（这是状态检查，不是 LLM 降级）

### 方案编排改造（保留并改造）

- `SchemeIntentService`：意图识别 LLM 失败 → 抛异常（不再默认放行）
- `SchemeGeneratorService`：上下文获取从"向量检索"改为"调用 WikiQueryService 获取相关 Wiki 页正文"
- `CheckItemCatalog`：保持不变（纯白名单，无 RAG 依赖）

---

## 具体文件变更清单

### A. 删除的文件（RAG 相关 / 无用代码）

| 文件 | 原因 |
|------|------|
| `service/WikiIndexService.java` | 纯 RAG（切块+嵌入+向量检索），全删 |
| `service/RetrieveService.java` | 纯向量检索服务，全删 |
| `service/SourceTracker.java` | 依赖向量结果 metadata，全删（来源追踪改到 WikiQueryService 内） |
| `service/StandardDocumentLoader.java` | 逻辑合并到新 PdfParseService（带缓存），旧文件删除 |
| `config/VectorStoreConfig.java` | Milvus 配置全删 |
| `config/WikiRuntimeInitializer.java` | 依赖 MilvusAvailability，重写为简化版 |
| `dto/RetrieveRequest.java` | RAG 请求 DTO，删 |
| `dto/RetrieveByPartRequest.java` | RAG 请求 DTO，删 |
| `dto/RetrieveResponse.java` | RAG 响应 DTO，删 |

### B. 新增的文件

| 文件 | 职责 |
|------|------|
| `service/PdfParseService.java` | Step 1：PDF 解析 + SHA-256 磁盘缓存复用 |
| `service/SourcePageCompileService.java` | Step 2：LLM 编译来源页（从 WikiGeneratorService 拆出） |
| `service/TopicPageGenerateService.java` | Step 3：LLM 生成主题页（从 WikiGeneratorService 拆出） |
| `service/WikiIndexGenerateService.java` | Step 4：生成 INDEX.md/AGENTS.md/log.md + 页面列表/读取（从 WikiIndexService 拆出非 RAG 部分） |
| `service/WikiIngestOrchestratorService.java` | 一键摄取编排（按序执行 4 步），替代旧 WikiIngestService |
| `service/WikiQueryService.java` | LLM 导航式问答（读 INDEX→选页→读页→答），替代 QueryService |
| `service/LlmCallService.java` | LLM 调用通用包装（超时+重试，失败抛异常不降级），从 WikiGeneratorService 提取复用 |
| `dto/IngestStepResult.java` | 单步摄取结果 DTO |
| `dto/IngestFullResult.java` | 一键摄取结果 DTO（含各步结果） |
| `dto/PageSelectResult.java` | LLM 页面选择结构化输出 DTO |

### C. 修改的文件

#### 后端 Java

| 文件 | 变更内容 |
|------|----------|
| `service/WikiGeneratorService.java` | **删除整个文件**，逻辑拆分到 SourcePageCompileService + TopicPageGenerateService + WikiIndexGenerateService + LlmCallService |
| `service/WikiIngestService.java` | **删除整个文件**，由 WikiIngestOrchestratorService 替代 |
| `service/QueryService.java` | **删除整个文件**，由 WikiQueryService 替代 |
| `service/SummaryService.java` | 保留，已是 LLM 直接读 Wiki（删除抽取式无关代码，精简） |
| `service/SchemeGeneratorService.java` | 改：上下文获取调用 WikiQueryService 而非向量检索；删除 SourceTracker 依赖 |
| `service/SchemeIntentService.java` | 改：LLM 失败抛异常而非默认放行 |
| `service/CheckItemCatalog.java` | 不变 |
| `service/WikiManifestService.java` | 改：简化为按文档粒度记录 SHA-256（支持单文档复用判断），删除 indexedDocumentCount 字段 |
| `controller/WikiController.java` | 改：增加 4 个分步端点 + 一键端点；保留 pages 列表/详情端点（改调 WikiIndexGenerateService） |
| `controller/QueryController.java` | 改：删除 /retrieve、/retrieve/part 端点；/quickstart 改调 WikiQueryService；/stream 改调 WikiQueryService 流式；删除 RetrieveService/QueryService 依赖 |
| `controller/SchemeController.java` | 改：generate 端点改调改造后的 SchemeGeneratorService；删除 contextTopK 参数（不再需要检索条数） |
| `controller/HealthController.java` | 改：删除 Milvus 状态、indexedDocumentCount；保留 PDF 清单、Wiki 页数、LLM 配置状态 |
| `config/AiClientConfig.java` | 改：保留 ChatClient + RestClient 超时；注释更新（不再提 embedding） |
| `config/QualityWikiProperties.java` | 改：删除 llmGenerationEnabled、chunkSize、maxNumChunks、defaultTopK、maxTopK、Milvus 内部类；保留路径/知识库ID/LLM超时重试/并行开关/llmChunkSize |
| `config/JacksonConfig.java` | 不变（若存在） |
| `domain/WikiManifest.java` | 改：删除 indexedDocumentCount 字段；SourceEntry 不变 |
| `domain/StandardDocument.java` | 不变 |
| `domain/StandardPart.java` | 不变 |
| `domain/PdfPage.java` | 不变 |
| `domain/WikiPage.java` | 不变 |
| `dto/SourceRef.java` | 改：删除 score 字段（无向量分数）；保留 pageId/title/fileName/partNumber/pageNumber/preview |
| `dto/AnswerResponse.java` | 不变（answer + sources） |
| `dto/QuestionRequest.java` | 改：删除 topK 字段（导航式不需要） |
| `dto/SchemeRequest.java` | 改：删除 contextTopK 字段 |
| `dto/WikiIngestResult.java` | 改：适配新分步结果结构 |
| `dto/WikiPageInfo.java` | 不变 |
| `dto/WikiPageDetail.java` | 不变 |
| `util/HashUtils.java` | 不变 |
| `util/MarkdownUtils.java` | 不变 |
| `util/StandardFileNameParser.java` | 不变 |
| `util/TextUtils.java` | 改：删除 extractRequirementLines（抽取式降级专用，已无用） |
| `QualityWikiApplication.java` | 不变 |

#### 配置文件

| 文件 | 变更内容 |
|------|----------|
| `pom.xml` | 删除 `spring-ai-milvus-store` 依赖；保留 spring-ai-starter-model-openai、pdf-reader、markdown-reader |
| `application.yml` | 删除 `spring.ai.openai.embedding` 段；删除 `quality.wiki` 下 chunk-size/max-num-chunks/default-top-k/max-top-k/milvus 段、llm-generation-enabled；保留 server/spring.ai.openai.chat/management/logging/quality.wiki 路径与 LLM 超时配置 |

#### 前端

| 文件 | 变更内容 |
|------|----------|
| `static/index.html` | 改：新增"摄取"分步页面（4 步卡片 + 一键按钮）；删除"向量检索""按部分检索"tab；问答 tab 去掉 top_k 输入；方案编排去掉 context_top_k |
| `static/app.js` | 改：新增分步摄取交互（每步独立调用 + 状态展示）；删除向量检索/按部分检索逻辑；问答改调新 API；方案编排去掉 topK |
| `static/style.css` | 改：新增分步摄取页面样式 |

---

## 详细实现步骤（执行顺序）

### Step 0: 准备
- 确认 `standard/` 下有 7 份 PDF
- 备份现有 `llm-wiki/` 目录（若需保留已编译内容）

### Step 1: 删除 RAG 依赖与降级代码
1. 删除文件：WikiIndexService, RetrieveService, SourceTracker, VectorStoreConfig, StandardDocumentLoader, QueryService, WikiIngestService, WikiGeneratorService
2. 删除 DTO：RetrieveRequest, RetrieveByPartRequest, RetrieveResponse
3. 修改 pom.xml：删除 spring-ai-milvus-store
4. 修改 application.yml：删除 embedding/milvus/chunk/topK 配置
5. 修改 QualityWikiProperties：删除 RAG 相关字段

### Step 2: 新建 LLM 调用通用服务
- 新建 `LlmCallService.java`：封装 ChatClient 调用 + 超时 + 指数退避重试，**全部失败抛 IllegalStateException，不返回 null 不降级**

### Step 3: 新建 PDF 解析服务（带缓存）
- 新建 `PdfParseService.java`：
  - `parseAll()`：扫描 standard/，对每个 PDF 调用 parseOne
  - `parseOne(path)`：算 SHA-256 → 查 storage/parsed-cache/<sha256>.json → 命中返回缓存 → 未命中用 PagePdfDocumentReader 解析 → 写缓存 → 返回
  - `parseOne(path, forceReparse)`：rebuild 时强制忽略缓存

### Step 4: 新建来源页编译服务
- 新建 `SourcePageCompileService.java`：
  - `compileAll(documents)`：对每份文档调 compileOne，支持并行（虚拟线程）
  - `compileOne(doc)`：按 SHA-256 查现有 sources/<slug>.md 的 frontmatter source_sha256，一致则跳过复用；不一致则调 LlmCallService 编译 → 写 sources/<slug>.md
  - 大文档分块逻辑保留（splitIntoChunksByPage + 逐块编译 + LLM 合并），但合并失败直接抛错（不再拼接降级）
  - prompt 构建逻辑从旧 WikiGeneratorService 迁移

### Step 5: 新建主题页生成服务
- 新建 `TopicPageGenerateService.java`：
  - `generateAll(sourcePages)`：对每个主题规调 generateOne
  - `generateOne(topic, sourcePages)`：调 LlmCallService 综合各来源页 → 写 topics/<slug>.md
  - 主题定义（TOPICS 列表）从旧 WikiGeneratorService 迁移
  - LLM 失败直接抛错

### Step 6: 新建索引与规则生成服务
- 新建 `WikiIndexGenerateService.java`：
  - `generateIndex(pages)`：生成 INDEX.md
  - `generateRules()`：生成 AGENTS.md
  - `appendLog(documents, pages)`：追加 log.md
  - `listWikiPages()`：扫描 Wiki 目录返回页面列表（从旧 WikiIndexService 迁移非 RAG 部分）
  - `readWikiPage(pageId)`：读取单页详情（从旧 WikiIndexService 迁移）
  - `scanWikiPageCount()`：统计页面数

### Step 7: 新建摄取编排服务
- 新建 `WikiIngestOrchestratorService.java`：
  - `ingestAll(rebuild)`：按序执行 parseAll → compileAll → generateAll → generateIndex，返回汇总结果
  - 每步失败即中止，返回已完成步骤 + 错误信息
  - manifest 写入在最后一步完成

### Step 8: 新建 LLM 导航式问答服务
- 新建 `WikiQueryService.java`：
  - `ask(question)`：
    1. 获取页面列表（调 WikiIndexGenerateService.listWikiPages）
    2. 第一次 LLM 调用：问题 + 页面标题/摘要 → 返回相关 pageId 列表（结构化输出 PageSelectResult）
    3. 读取选中页面正文
    4. 第二次 LLM 调用：问题 + 选中页面正文 → 返回答案
    5. 返回 AnswerResponse（answer + sources）
  - `prepareStream(question)` + `streamAnswer(ctx, consumer)`：流式版本（第二次调用用 stream）
  - 无 Wiki 页时返回提示（状态检查非降级）

### Step 9: 改造方案编排
- 修改 `SchemeIntentService`：LLM 异常抛 IllegalStateException（删除 passByDefault 兜底）
- 修改 `SchemeGeneratorService`：上下文获取改调 WikiQueryService 获取相关页面正文（删除 wikiIndexService.similaritySearch + sourceTracker 依赖）

### Step 10: 改造 Controller 层
- 修改 `WikiController`：新增 4 个分步端点 + 一键端点；pages 端点改调 WikiIndexGenerateService
- 修改 `QueryController`：删除 retrieve 端点；quickstart/stream 改调 WikiQueryService；删除 topK 参数
- 修改 `SchemeController`：generate 改调改造后 SchemeGeneratorService；删除 contextTopK
- 修改 `HealthController`：删除 Milvus 状态；保留 PDF/Wiki/LLM 状态

### Step 11: 改造配置与初始化
- 修改 `QualityWikiProperties`：删除 RAG 字段
- 修改 `AiClientConfig`：保留 ChatClient + RestClient 超时
- 新建简化版 `WikiRuntimeInitializer`：删除 MilvusAvailability 依赖，仅检查 Wiki 目录 + auto-ingest

### Step 12: 改造前端
- 修改 `index.html`：
  - 新增"摄取"分步页面（4 个步骤卡片 + 一键摄取按钮 + 每步状态展示区）
  - 删除"向量检索""按部分检索"导航项
  - 问答 tab 删除 top_k 输入
  - 方案编排 tab 删除 context_top_k 输入
  - 使用说明更新（删除 RAG/Milvus 描述，改为分步摄取 + LLM 导航问答说明）
- 修改 `app.js`：
  - 新增分步摄取交互逻辑（4 个独立调用 + 一键调用）
  - 删除向量检索/按部分检索事件
  - 问答/流式改调新 API（无 topK）
  - 方案编排去掉 topK
- 修改 `style.css`：新增分步摄取页面样式

### Step 13: 清理与验证
- 编译：`mvn clean compile` 确认无编译错误
- 启动应用，访问 / 确认页面正常
- 执行分步摄取 Step 1 → 确认 storage/parsed-cache/ 生成缓存 JSON
- 再次执行 Step 1 → 确认全部命中缓存（不重新解析 PDF）
- 执行 Step 2-4 → 确认 llm-wiki/ 生成 sources/topics/INDEX.md
- 执行一键摄取（rebuild=true）→ 确认全流程
- 测试问答 → 确认 LLM 导航式返回答案
- 测试方案编排 → 确认上下文来自 Wiki 而非向量检索
- 断开 LLM 网关 → 确认报错而非降级

---

## 假设与决策

1. **查询方式**：LLM 导航式（用户确认）—— 第一次 LLM 读页面标题/摘要选页，第二次 LLM 读选中页面正文答题
2. **方案编排**：保留并改造（用户确认）—— 上下文改从 WikiQueryService 获取
3. **LLM 失败处理**：全部抛异常返回错误，不降级不硬编码（用户要求）
4. **PDF 解析缓存**：磁盘 JSON 缓存 by SHA-256，路径 storage/parsed-cache/<sha256>.json
5. **来源页复用**：按文档 SHA-256 判断，单个 PDF 未变则不重新编译其来源页
6. **分步数量**：4 步（PDF 解析 / 来源页编译 / 主题页生成 / 索引生成），基于实际 LLM Wiki 编译流程
7. **Milvus 完全移除**：删除依赖、配置、代码、前端展示
8. **embedding 配置移除**：spring.ai.openai.embedding 段删除（不再需要嵌入模型）
9. **markdown-reader 依赖**：保留（SummaryService 读取 Wiki Markdown 可能用到，且无副作用）
10. **WikiManifest**：保留但简化，删除 indexedDocumentCount（向量数），保留按文档 SHA-256 记录用于复用判断
11. **前端 tab 调整**：删除"向量检索""按部分检索"，保留"Wiki 问答""全文总结""流式回答""方案编排""Wiki 浏览""使用说明"，新增"摄取"分步页面
12. **SourceRef**：删除 score 字段（无向量分数），来源 = LLM 选中的 Wiki 页

## 验证步骤

1. `mvn clean compile` 编译通过
2. 应用启动无 Milvus 依赖、无 embedding 配置
3. GET /api/health 返回不含 Milvus 字段
4. 分步摄取 Step 1 执行后 storage/parsed-cache/ 有缓存文件
5. 重复 Step 1 全部命中缓存（日志确认）
6. Step 2-4 生成完整 llm-wiki/ 结构
7. 一键摄取（rebuild）全流程通过
8. 问答返回 LLM 基于已编译 Wiki 的答案 + 来源页面
9. 方案编排上下文来自 Wiki 而非向量检索
10. 关闭 LLM 网关后摄取/问答均返回明确错误（不降级）
