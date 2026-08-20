# 质检规范 LLM Wiki 知识库问答系统

基于 **LLM Wiki 范式**的实景三维质检规范知识库问答与质检方案编排系统。系统采用「摄入时编译」理念，将原始 PDF 规范文档一次性编译为结构化、互联、可迭代的 Markdown Wiki 知识层，再基于 Wiki 做检索、问答、总结与方案生成。

---

## 一、业务说明

### 1.1 业务背景

本项目服务于**实景三维质检**场景。质检大数据支撑库中包含 7 份《时空数据规范》PDF（第 1~7 部分），覆盖数据分类与基本规定、检测点、检测线、标志性地物、重要要素、高精度栅格数据、资源数据等业务领域。质检业务人员需要：

- 快速查询规范条款（如"检测点坐标精度要求"、"字段命名规范"）
- 全文归纳规范核心内容
- 根据自然语言需求自动编排结构化质检方案（选择检查项 + 推断参数）

### 1.2 业务能力

| 能力 | 说明 |
|---|---|
| **Wiki 知识库编译** | 一次性把 7 份 PDF 编译为结构化 Markdown Wiki 页面（来源页 + 跨文档主题页 + 索引 + 规则） |
| **RAG 问答** | 基于已编译的 Wiki 知识做检索增强问答，答案带双重来源溯源（Wiki 页 + 原 PDF 页码） |
| **纯向量检索** | 不调用 LLM 的检索能力，支持按文件名/规范部分编号过滤 |
| **全文总结** | 遍历全部 Wiki 页面做归纳总结，超长内容分批归纳再合并 |
| **流式问答** | SSE 逐 token 推送，适合长答案实时展示 |
| **质检方案编排** | 自然语言需求 → 意图识别 → 检索规范上下文 → LLM 生成结构化方案 → 白名单校验 |
| **Wiki 浏览管理** | 页面列表、详情查看、摄取/重建触发 |

### 1.3 与传统 RAG 的业务区别

传统 RAG「查询时检索」直接把原始 PDF 切块入向量库，每次查询从零检索、知识无积累、跨文档推理弱。

本系统「摄入时编译」：知识只编译一次，**查询阶段只读取已编译的 Wiki 页面**，不重新检索原始片段。核心改进在于：

- 查询命中**已综合、已结构化**的 Wiki 知识，而非原始片段
- 通过 frontmatter 元数据**回溯到原始 PDF 页码**
- 主题页建立**跨文档交叉引用**网络，提升跨部分推理能力
- 编译算力前置，查询速度更快、成本更低

---

## 二、框架与架构

### 2.1 技术栈

| 维度 | 选型 | 说明 |
|---|---|---|
| 开发语言 | **Java 21** | Spring Boot 4.x 基线要求；利用虚拟线程实现并行编译与流式处理 |
| 应用框架 | **Spring Boot 4.1.0** | 承载 HTTP API、静态前端、自动配置 |
| AI 框架 | **Spring AI 2.0.0** | 提供 ChatClient、EmbeddingModel、VectorStore、PDF Reader、结构化输出 |
| 向量库 | **Milvus** | IVF_FLAT 索引 + COSINE 相似度，1024 维向量 |
| 嵌入模型 | **Qwen3-Embedding-0.6B** | OpenAI-compatible 网关接入，输出 1024 维 |
| 对话模型 | **gpt-5.4**（可配置） | OpenAI-compatible 网关接入 |
| 构建工具 | **Maven** | spring-boot-starter-parent 4.1.0 管理依赖 |
| 前端 | 原生 HTML/JS/CSS | Spring Boot 静态资源托管，多面板 Web 页面 |

### 2.2 LLM Wiki 三层架构

```
┌─────────────────────────────────────────────────────────┐
│ Layer 3: 规则文件层 (llm-wiki/AGENTS.md)                │
│   定义 Wiki 分类标准、frontmatter 规范、更新规则、        │
│   矛盾处理逻辑、交叉链接约定。约束 LLM 编译行为。         │
├─────────────────────────────────────────────────────────┤
│ Layer 2: Wiki 知识层 (llm-wiki/)  ← LLM 编译产物         │
│   ├─ INDEX.md          全局索引（页面目录 + 分类导航）    │
│   ├─ log.md            摄取/重建操作日志                  │
│   ├─ sources/          按规范部分组织的来源页              │
│   │   ├─ part1_数据分类与基本规定.md                      │
│   │   └─ part2_检测点.md ... part7_资源数据.md            │
│   └─ topics/           跨文档主题页（带交叉链接）          │
│       ├─ 空间基准与坐标系.md                              │
│       ├─ 质检检查项能力域.md                              │
│       └─ 数据组织与字段规范.md                            │
├─────────────────────────────────────────────────────────┤
│ Layer 1: 原始资料层 (standard/)  ← 只读事实来源          │
│   7 份 PDF（第1~7部分），应用只读取不修改                 │
└─────────────────────────────────────────────────────────┘
```

### 2.3 工程结构

```
e:\project\agent\wiki
├── standard/                          # Layer 1: 原始 PDF 规范（只读）
├── llm-wiki/                          # Layer 2: LLM 编译的 Wiki 知识层（运行时生成）
├── storage/                           # 运行时元信息（manifest）
├── src/main/java/com/tudou/agent/wiki/
│   ├── QualityWikiApplication.java    # 启动类
│   ├── config/                        # 配置层
│   │   ├── AiClientConfig.java        # ChatClient Bean
│   │   ├── QualityWikiProperties.java # 业务配置（路径/切块/TopK/Milvus）
│   │   ├── VectorStoreConfig.java     # Milvus 容错配置（懒加载+可达性探测）
│   │   ├── JacksonConfig.java         # ObjectMapper 显式配置
│   │   └── WikiRuntimeInitializer.java# 启动编排（自动摄取/状态校验）
│   ├── controller/                    # REST 接口层
│   │   ├── HealthController.java      # 健康检查
│   │   ├── WikiController.java        # Wiki 摄取/浏览
│   │   ├── QueryController.java       # 问答/检索/总结/流式
│   │   └── SchemeController.java      # 质检方案编排
│   ├── domain/                        # 领域模型（不可变 record）
│   │   ├── StandardDocument.java      # 一份 PDF 的完整抽取结果
│   │   ├── StandardPart.java          # PDF 基础信息（编号/名称/哈希）
│   │   ├── PdfPage.java               # PDF 单页文本
│   │   ├── WikiPage.java              # LLM Wiki Markdown 页面
│   │   └── WikiManifest.java          # 构建清单（幂等判断）
│   ├── dto/                           # 数据传输对象（record）
│   ├── service/                       # 核心业务服务
│   │   ├── WikiGeneratorService.java  # ★ LLM Wiki 编译器（范式核心）
│   │   ├── WikiIndexService.java      # Wiki 索引（切块+嵌入+检索）
│   │   ├── WikiIngestService.java     # 摄取编排（加载→判断→编译→索引→清单）
│   │   ├── QueryService.java          # RAG 问答
│   │   ├── RetrieveService.java       # 纯检索（元数据过滤）
│   │   ├── SummaryService.java        # 全文总结
│   │   ├── SchemeIntentService.java   # 方案意图识别
│   │   ├── SchemeGeneratorService.java# 方案生成（白名单校验）
│   │   ├── SourceTracker.java         # 来源追踪（双重溯源）
│   │   ├── CheckItemCatalog.java      # 27 项预定义检查项白名单
│   │   ├── StandardDocumentLoader.java# PDF 加载（页级文本+哈希）
│   │   └── WikiManifestService.java   # manifest 读写
│   └── util/                          # 工具类
│       ├── HashUtils.java             # SHA-256
│       ├── MarkdownUtils.java         # frontmatter 解析
│       ├── StandardFileNameParser.java# 文件名解析（第N部分 名称）
│       └── TextUtils.java             # 文本清洗/抽取式降级
└── src/main/resources/
    ├── application.yml                # 配置
    └── static/                        # 前端（index.html/app.js/style.css）
```

---

## 三、技术实现细节

### 3.1 LLM Wiki 编译器（WikiGeneratorService）★ 范式核心

这是整个系统最核心的服务，实现「摄入时编译」范式：一次性通读原始 PDF，调用 LLM 把零散原始资料编译为结构化 Markdown Wiki 页面。

#### 三层产出

1. **来源页**（`sources/partN_名称.md`）：每份 PDF 编译为一个结构化页面，含 YAML frontmatter（`title/summary/part_number/source_file/source_sha256/category`）+ 正文（适用范围、数据组织、字段规范、质量要求、坐标精度等结构化小节）+ 原始来源回溯（标注 PDF 页码）
2. **主题页**（`topics/*.md`）：综合多份 PDF 中相关概念（空间基准与坐标系、质检检查项能力域、数据组织与字段规范），页面间用 Markdown 链接交叉引用
3. **索引与规则**：`INDEX.md`（页面目录 + 分类导航）+ `AGENTS.md`（维护约束规则）+ `log.md`（操作日志）

#### 大文档分块编译策略

PDF 文本超过 `llmChunkSize`（默认 12000 字符）时，采用「分块 + 逐块编译 + 合并」策略：

- 以**「页」为语义边界**切分（`splitIntoChunksByPage`），避免把同一页内容切成两半
- 单页内容超限时退化为该页内部按字符切分，但仍标注页码供 LLM 回溯
- 每个 chunk 分别调用 LLM 编译（`buildChunkSourcePrompt`）
- 多块结果调用 LLM 做一次合并（`buildMergeSourcePrompt`），去重并统一结构
- 合并失败时兜底为拼接各分块正文（去 frontmatter）

#### 并行编译（Java 21 虚拟线程）

`parallelSourcePageEnabled=true` 时，多份 PDF 使用 `Executors.newVirtualThreadPerTaskExecutor()` 并行编译。单个 PDF 失败不影响其他，异常被捕获并记录。并行任务的总超时按 `(超时秒 + 退避等待) * (重试次数+1) + 安全余量` 计算。

#### LLM 调用容错（超时 + 指数退避重试）

`callLlmWithTimeoutAndRetry` 方法封装了通用的 LLM 调用保护：

- 每次调用在独立虚拟线程中执行，通过 `Future.get(timeoutSec)` 实现"放弃等待"语义
- 超时/异常后按指数退避重试：第 N 次重试等待 `retryBackoffMs * 2^(N-1)`
- 全部失败返回 null，由调用方触发降级

#### 降级策略

`llm-generation-enabled=false` 或 LLM 调用失败时，使用 `TextUtils.extractRequirementLines` 抽取式生成可调试 Markdown：

- 从 PDF 文本中提取包含"应、必须、要求、检查、质量、精度、坐标、字段"等关键词的规范性句子
- 生成的页面虽不如 LLM 综合自然，但保证无 API Key 时链路仍可用，支撑检索调试

#### frontmatter 补齐

LLM 偶尔会遗漏 frontmatter，`ensureFrontmatter` 方法在写入前检查并补齐最小版本，保证后续索引与解析的稳定性。

### 3.2 Wiki 索引服务（WikiIndexService）

负责把 LLM 编译产出的 Wiki Markdown 页面切块、嵌入并写入 Milvus，并提供基于向量相似度的检索能力。

#### 索引流程

1. **删除旧数据**：按 `knowledge_base_id` metadata 过滤删除，避免重复写入（`deleteOldKnowledge`）
2. **扫描 Wiki 文件**：遍历 `llm-wiki/` 下 `.md` 文件，排除 `INDEX.md`/`log.md`/`AGENTS.md` 等元文件
3. **解析 frontmatter → 构造 Document**：每个 chunk 的 metadata 包含 `knowledge_base_id`、`wiki_page_id`、`title`、`part_number`、`source_file`、`file_name`、`file_path`、`category`、`summary`，支撑来源追踪与过滤检索。正文去除 frontmatter，避免元数据污染嵌入向量
4. **切块**：按字符数切分（`chunkSize` 默认 800），在段落/句子边界尽量切分，保留 `chunkSize/8` 重叠避免割裂语义。每个 chunk 继承父 Document 的全部 metadata
5. **写入向量库**：分批（每批 50 条）调用 `VectorStore.add`，由 `EmbeddingModel` 自动嵌入写入

#### 检索能力

- `similaritySearch(question, topK, fileNameFilter)`：向量相似度检索，可选按 `file_name` metadata 过滤
- `similaritySearchByPart(question, partNumber, topK)`：按 `part_number` metadata 过滤检索
- 使用 Spring AI `SearchRequest.builder().filterExpression()` 构建过滤表达式

#### 边界探测（findBoundary）

切块时在 `[start, end]` 范围内寻找最近的段落/句子边界（`\n`、`。`、`；`、`;`），避免在句子中间切断。

### 3.3 Milvus 容错配置（VectorStoreConfig）

解决 Spring AI Milvus 自动配置在 Spring Boot 4.1 下的核心问题：启动时急切实例化 `milvusClient` 并建立 gRPC 连接，Milvus 不可达时应用无法启动。

#### 三层防御策略

1. **Bean 定义级 Lazy**：`BeanFactoryPostProcessor` 扫描所有名字含 `milvus`/`vectorstore` 的 Bean 定义，设置 `lazyInit=true`，启动时只注册不实例化
2. **注入点级 Lazy**：下游 Service 构造 `VectorStore` 参数加 `@Lazy`，首次调用时才走真实初始化
3. **运行时可达性探测**：`MilvusAvailability` 封装探测逻辑，首次调用触发空检索验证连接，结果缓存避免反复重连。提供 `reset()` 供运维手动修复后重连

#### 手动配置 Milvus（规避 starter 问题）

不使用 `spring-ai-starter-vector-store-milvus` 自动配置，改用核心模块 `spring-ai-milvus-store` 手动创建：

- `MilvusServiceClient`：通过 `ConnectParam.Builder.withUri(uri)` 显式指定连接地址，避免 host/port 绑定失效回退 localhost
- `MilvusVectorStore`：Builder 模式配置 `collectionName`/`databaseName`/`embeddingDimension`/`indexType`/`metricType`/`initializeSchema`

### 3.4 摄取编排（WikiIngestService）

编排完整的摄取流程，关键决策逻辑：

| 场景 | 行为 |
|---|---|
| `rebuild=true` | 清空并重新编译 Wiki，重建向量索引 |
| `rebuild=false` 且 PDF SHA-256 未变化 | 跳过编译，仅扫描现有 Wiki 页入索引（复用成果，省 LLM 成本） |
| `rebuild=false` 且 PDF 有变化 | 重新编译全部 Wiki |
| Milvus 不可达 | 立即返回 `milvus_unavailable`，避免白跑 PDF 加载 + LLM 编译 |

幂等判断依赖 `WikiManifestService.sourcesUnchanged`：比较当前 PDF 的文件名、部分编号、SHA-256 与 manifest 记录是否完全一致。

### 3.5 RAG 问答（QueryService）

基于已编译的 Wiki 知识库做问答，与传统 RAG 的区别是检索对象是 LLM 已编译的结构化 Wiki 页面而非原始 PDF 片段。

#### 问答流程

1. `WikiIndexService.similaritySearch` 检索相关 Wiki chunk
2. 拼装上下文（每条标注来源 Wiki 页标题与文件名）
3. 构建 RAG prompt（强调按 Wiki 知识作答、不得编造、标注来源）
4. `ChatClient.prompt().user(prompt).call().content()` 合成答案
5. `SourceTracker.toSourceRefs` 转为来源引用列表

#### 流式问答

`prepareStream` 预先检索并构建上下文与来源，`streamAnswer` 通过 `ChatClient.stream().content().subscribe(consumer)` 逐 token 回调。控制器在虚拟线程中执行，通过 `SseEmitter` 推送给前端，流式结束后一次性推送来源信息。

### 3.6 来源追踪（SourceTracker）

实现**双重溯源**：既展示 LLM 参考的 Wiki 页面（`pageId`/`title`），也回溯到原始 PDF 事实来源（`fileName`/`partNumber`/`pageNumber`）。

- 从检索结果的 metadata 提取 `wiki_page_id`、`title`、`file_name`、`file_path`、`part_number`、`page_number`
- 兼容多种向量库的 score 字段（`score`/`distance`/`similarity`），保留 4 位小数
- 生成 200 字以内的来源预览（压缩为单行）

### 3.7 质检方案编排

#### 意图识别（SchemeIntentService）

方案生成前的轻量 LLM 意图识别，判断用户输入是否为真实质检方案要求：

- 注入 `CheckItemCatalog.formatForPrompt()` 作为系统能识别的质检能力域参照
- 使用 Spring AI 结构化输出：`ChatClient.prompt().user(prompt).call().entity(IntentResult.class)`，LLM 返回直接映射为 `IntentResult` record
- 失败策略：LLM 调用全部失败时直接抛异常，不默认放行，避免在模型不可用时生成不可靠方案

#### 方案生成（SchemeGeneratorService）

自然语言 → 结构化质检方案，关键校验逻辑保证下游可执行：

1. 检索 Wiki 规范上下文，让 LLM 能推断字段名/阈值
2. 组装 prompt（规范上下文 + 检查项清单 + 用户需求 + 输出规则）
3. `ChatClient.prompt().user(prompt).call().entity(QualitySchemeResponse.class)` 结构化输出
4. **白名单二次校验**（`validateAndFill`）：
   - `checkCode` 必须在 `CheckItemCatalog` 白名单中，非法项过滤并记录
   - 用清单中的标准 `checkName` 覆盖模型输出，避免 LLM 写错名称
   - 将图层名统一提升为顶层 `dataName`，兼容清理旧版 `params.data_name`
   - 只保留检查项声明的规则参数，并补齐缺失参数（缺失补 null），保证下游拿到稳定键集合

#### 检查项白名单（CheckItemCatalog）

预定义 27 项质检检查项，覆盖字段检查、几何检查、坐标系检查、图层一致性、值域、时间有效性、编码匹配等能力域。每项含 `checkCode`/`checkName`/`checkDesc`/`paramNames`/执行 URL，其中 `paramNames` 只表示规则特有参数，通用图层名由生成方案检查项的顶层 `dataName` 承载。`formatForPrompt()` 会输出通用说明、逐项规则参数说明与示例值，帮助 LLM 更稳定地生成可执行方案（刻意不放执行 URL 以减少无关 token）。

### 3.8 全文总结（SummaryService）

遍历全部 Wiki 页面做归纳总结，对应原 LlamaIndex 的 `tree_summarize`：

- 读取全部 Wiki Markdown 正文（去 frontmatter，排除元文件）
- 上下文 ≤ 24000 字符时单次 LLM 总结
- 超长时分批归纳再合并：按字符阈值切分多批，各批独立归纳后调用 LLM 合并为连贯的全局总结

### 3.9 PDF 加载（StandardDocumentLoader）

- 扫描 `standard/` 目录下 PDF，按文件名排序
- `StandardFileNameParser.parse` 从文件名「第N部分 名称.pdf」解析部分编号与名称
- `HashUtils.sha256` 计算文件哈希，供 manifest 幂等判断
- Spring AI `PagePdfDocumentReader` + `PdfDocumentReaderConfig`（每页一个 Document，保留页码 metadata）
- `TextUtils.cleanPdfText` 清洗 PDF 文本：去除页码行、目录点线、重复空白

### 3.10 启动编排（WikiRuntimeInitializer）

实现 `ApplicationRunner`，启动时根据配置决定行为：

- `auto-ingest-on-startup=true`：先探测 Milvus 可达性，可达则自动触发摄取（rebuild=false），不可达则跳过并 WARN，应用仍正常启动
- 否则仅校验 Wiki 目录是否存在，打印状态提示

### 3.11 配置体系（application.yml）

所有配置通过环境变量可覆盖，关键配置项：

```yaml
quality:
  wiki:
    standard-dir: standard          # 原始 PDF 目录（只读）
    wiki-dir: llm-wiki              # Wiki 输出目录
    storage-dir: storage            # manifest 存储目录
    knowledge-base-id: quality_llm_wiki
    auto-ingest-on-startup: false   # 启动时是否自动摄取
    llm-generation-enabled: true    # 是否优先用 LLM 生成 Wiki
    llm-chunk-size: 12000           # LLM 单次最大字符数
    llm-call-timeout-seconds: 90    # LLM 调用超时
    llm-max-retries: 2              # LLM 重试次数
    llm-retry-backoff-ms: 3000      # 重试退避基础值（指数退避）
    parallel-source-page-enabled: true  # 并行编译（虚拟线程）
    chunk-size: 800                 # Wiki 切块大小
    max-num-chunks: 500             # 最大 chunk 数
    default-top-k: 3                # 默认检索条数
    max-top-k: 10                   # 最大检索条数
    milvus:
      uri: http://milvus-dev1.e-tudou.com:19530
      database-name: kernel_data_platform
      collection-name: quality_scheme_llm_wiki
      embedding-dimension: 1024
      index-type: IVF_FLAT
      metric-type: COSINE
      initialize-schema: true
```

---

## 四、REST API

| 方法 | 路径 | 说明 |
|---|---|---|
| GET | `/api/health` | 健康检查：服务状态、知识库 ID、PDF 清单、Wiki 页数、Milvus 连接、向量文档数 |
| POST | `/api/wiki/ingest?rebuild=false` | 触发摄取/重建，返回 `WikiIngestResult` |
| GET | `/api/wiki/pages` | 列出全部 Wiki 页面（含 frontmatter 元信息） |
| GET | `/api/wiki/pages?pageId=...` | 查看指定 Wiki 页面详情（元信息 + Markdown 内容，`pageId` 支持 `sources/...`、`topics/...` 这类带斜杠的分层 ID） |
| POST | `/api/quickstart` | RAG 问答，返回 `AnswerResponse`（答案 + 来源） |
| POST | `/api/async` | 异步查询（与 quickstart 一致，兼容旧前端） |
| POST | `/api/retrieve` | 纯向量检索（可选文件名过滤） |
| POST | `/api/retrieve/part` | 按规范部分编号检索 |
| POST | `/api/summary` | 全文总结 |
| POST | `/api/stream` | SSE 流式问答（逐 token 推送） |
| GET | `/api/scheme/check-items` | 返回 28 项预定义检查项清单 |
| POST | `/api/scheme/generate` | 意图识别 + 方案生成，返回 `QualitySchemeResponse` 或拒绝响应 |

---

## 五、运行与部署

### 5.1 前置条件

- JDK 21+（本机 JDK 25 兼容运行 21 字节码）
- Maven
- Milvus 向量库（可访问，否则检索/摄取功能不可用，但应用仍可启动）
- OpenAI-compatible 模型网关（可访问，否则 Wiki 生成降级为抽取式，问答/方案生成不可用）

### 5.2 编译与启动

```bash
# 编译
mvn clean compile

# 启动（默认端口 8082）
mvn spring-boot:run

# 首次摄取（编译 Wiki + 建立向量索引）
curl -X POST "http://localhost:8082/api/wiki/ingest"

# 健康检查
curl http://localhost:8082/api/health
```

### 5.3 前端访问

浏览器打开 `http://localhost:8082/`，提供多面板 Web 界面：RAG 问答、向量检索、按部分检索、全文总结、流式回答、方案编排、Wiki 浏览、使用说明。

---

## 六、关键设计决策

1. **索引对象升级为 Wiki 页面**：原 RAG 直接索引原始 PDF 切块；本系统索引 LLM 编译后的 Wiki Markdown 切块，查询命中结构化知识而非原始片段
2. **Wiki 生成含降级策略**：LLM 不可用时用抽取式生成可调试 Markdown，保证无 API Key 也能联调链路
3. **来源追踪双重溯源**：`SourceRef` 同时携带 Wiki 页面信息和原始 PDF 信息，符合「Wiki 答案可回溯到 PDF 事实来源」
4. **方案生成白名单二次校验**：即使 LLM 幻觉产生非法 checkCode，服务端用 `CheckItemCatalog` 过滤并补齐缺失参数，保证下游可执行
5. **Milvus 三层容错**：懒加载 + 注入点 Lazy + 可达性探测，Milvus 不可达时不阻断应用启动
6. **幂等摄取**：基于 PDF SHA-256 的 manifest 判断，来源未变化时跳过编译，复用已有 Wiki 成果
7. **Java 21 虚拟线程**：并行编译多份 PDF、流式问答、LLM 调用超时控制均基于虚拟线程，IO 密集场景开销极低
