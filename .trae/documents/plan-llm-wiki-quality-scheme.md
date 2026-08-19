# 质检规范 LLM Wiki 知识库问答系统 · 实施方案

## 一、方案概述

基于 Andrej Karpathy 于 2026 年 4 月提出的 **LLM Wiki 范式**，将原有基于 LlamaIndex 的传统 RAG 质检规范问答系统重构为「摄入时编译」的知识库系统，并用 **Java 21 + Spring Boot 4.1.0 + Spring AI 2.0** 技术栈在当前 `e:\project\agent\wiki` 目录实现。

### LLM Wiki 核心理念（重构依据）

传统 RAG「查询时检索」痛点：每次查询从零检索、知识无积累、跨文档推理弱、重复计算成本高。
LLM Wiki「摄入时编译」范式：**知识只编译一次，随后持续更新**。

- 三层架构：原始资料层（`standard/` PDF，只读）→ Wiki 知识层（`llm-wiki/` Markdown，LLM 编译维护）→ 规则文件层（`AGENTS.md`，维护约束）。
- LLM 一次性通读原始 PDF，编译为结构化、互联、可迭代的 Markdown Wiki 页面（含摘要、分类、交叉链接、frontmatter 元数据）。
- 查询阶段直接读取已编译的 Wiki 页面，不重新检索原始片段，速度更快、成本更低、可溯源。
- 摄入即编译：核心算力前置到文档导入阶段；查询阶段只读取编译成果。

### 技术栈确认

| 维度 | 选型 | 依据 |
|---|---|---|
| 开发语言 | **Java 21** | 用户指定；Spring Boot 4.x 基线要求 Java 17+，本机 JDK 25 兼容运行 21 字节码 |
| 框架 | **Spring Boot 4.1.0 + Spring AI 2.0.0** | 用户指定；现有骨架已采用；Spring AI 提供 ChatModel/EmbeddingModel/VectorStore(Milvus)/PDF Reader/结构化输出 |
| 向量库 | **Milvus** | 现有配置已接入；质检规范更新频率低，一次编译可长期复用 |
| 模型 | OpenAI-compatible（gpt-4.1-mini + text-embedding-3-small） | 现有 application.yml 已配置 |
| 构建工具 | Maven（现有 pom.xml） | 已就绪 |

> 结论：沿用现有骨架的技术选型，无需更换框架。Spring AI 2.0 已覆盖 ChatClient、EmbeddingModel、MilvusVectorStore、PagePdfDocumentReader、MarkdownDocumentReader、TokenTextSplitter、结构化输出（BeanOutputConverter）等所需能力，与 LLM Wiki 范式完全契合。

---

## 二、现状分析

### 现有 Java 骨架（已实现，全部保留复用）

| 模块 | 文件 | 状态 | 作用 |
|---|---|---|---|
| 启动类 | `QualityWikiApplication.java` | ✅ 完整 | Spring Boot 入口 |
| 配置 | `pom.xml` / `application.yml` | ✅ 完整 | 依赖、端口、模型、Milvus、业务路径 |
| AI 配置 | `AiClientConfig.java` | ✅ 完整 | ChatClient Bean |
| 业务配置 | `QualityWikiProperties.java` | ✅ 完整 | standard/wiki/storage 三目录、知识库 ID、切块参数、topK |
| PDF 加载 | `StandardDocumentLoader.java` | ✅ 完整 | 扫描 PDF→PagePdfDocumentReader→PdfPage（页级文本+哈希） |
| Manifest | `WikiManifestService.java` | ✅ 完整 | 清单读写、SHA-256 幂等判断 |
| 检查项目录 | `CheckItemCatalog.java` | ✅ 完整 | 28 项预定义检查项白名单（与 Python 版一致） |
| 领域模型 | `StandardDocument/StandardPart/PdfPage/WikiPage/WikiManifest` | ✅ 完整 | 不可变 record |
| DTO | 12 个 record | ✅ 完整 | 请求/响应对象，字段兼容旧系统 snake_case |
| 工具 | `HashUtils/MarkdownUtils/StandardFileNameParser/TextUtils` | ✅ 完整 | 哈希、Markdown 解析、文件名解析、文本清洗 |

### 缺失部分（本方案需实现）

LLM Wiki 范式的「编译 + 索引 + 查询 + 编排 + API + 前端」核心业务逻辑全部缺失：

1. **Wiki 编译器**（LLM Wiki 核心）—— PDF → 结构化 Markdown Wiki 页面
2. **Wiki 索引服务** —— Wiki 页面切块 + 嵌入 + 写入 Milvus
3. **摄取编排服务** —— 加载 PDF → manifest 判断 → 编译 Wiki → 索引 → 写清单
4. **查询服务** —— RAG 问答（检索 Wiki + ChatClient 合成 + 来源追踪）
5. **检索服务** —— 纯检索 + 元数据过滤（按文件名/部分编号）
6. **总结服务** —— 全文归纳
7. **方案意图识别 + 方案生成服务** —— 自然语言 → 结构化质检方案
8. **REST 控制器** —— 健康检查、Wiki 管理、问答检索、总结、流式、方案编排
9. **静态前端** —— 多面板 Web 页面
10. **AGENTS.md 规则文件** —— LLM Wiki 第三层（维护约束）

---

## 三、LLM Wiki 三层架构映射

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
│   │   ├─ part2_检测点.md ... part7_资源数据.md            │
│   └─ topics/           跨文档主题/概念页（带交叉链接）      │
│       ├─ 空间基准与坐标系.md                              │
│       ├─ 质检检查项能力域.md                              │
│       └─ 数据组织与字段规范.md                            │
├─────────────────────────────────────────────────────────┤
│ Layer 1: 原始资料层 (standard/)  ← 只读事实来源          │
│   7 份 PDF（第1~7部分），应用只读取不修改                 │
└─────────────────────────────────────────────────────────┘
```

**与原 RAG 的关键区别**：原系统直接把原始文档切块入向量库；本系统先把 PDF 编译为结构化 Wiki Markdown，再对 Wiki 页面切块索引。查询命中 Wiki 页面（已综合、已结构化），并通过 frontmatter 回溯到原 PDF 页码。

---

## 四、拟议变更（按模块详细说明）

> 路径基准：`src/main/java/com/tudou/agent/wiki/`（下文简称 `~/`）
> 资源基准：`src/main/resources/`

### 模块 1：Wiki 编译器（LLM Wiki 核心）★

**文件**：`~/service/WikiGeneratorService.java`（新建）

**职责**：读取 `StandardDocumentLoader` 产出的 `StandardDocument`（页级 PDF 文本），调用 `ChatClient` 编译为结构化 Markdown Wiki 页面，写入 `llm-wiki/` 目录。

**实现要点**：
- 入参：`List<StandardDocument>`（7 份 PDF）。
- 对每份 PDF 调用 LLM 生成「来源页」：含 YAML frontmatter（`title/summary/part_number/source_file/source_sha256`）+ 正文（适用范围、数据组织、字段规范、质量要求、坐标精度等结构化小节）+ 原始来源回溯（标注 PDF 页码）。
- 生成跨文档「主题页」（topics/）：综合多份 PDF 中相关概念（如坐标系、质检能力域、数据组织规范），页面间用 `[[]]` 或 Markdown 链接交叉引用，符合 LLM Wiki「价值在连接」理念。
- 生成 `INDEX.md`（页面目录 + 分类导航）和追加 `log.md`（操作日志）。
- **降级策略**：`quality.wiki.llm-generation-enabled=false` 或 LLM 调用失败时，使用 `TextUtils.extractRequirementLines` 抽取式生成可调试 Markdown，保证链路可用。
- **详细日志**：入参 PDF 数/总页数、每份 PDF 编译耗时、LLM 调用入参摘要（PDF 文本截断长度）、生成的 Wiki 页路径与字符数、降级触发原因、交叉链接数。

**调用链**：`WikiIngestService` → `StandardDocumentLoader.loadAll()` → `WikiGeneratorService.generate(documents)` → 写 `llm-wiki/**/*.md`。

### 模块 2：Wiki 索引服务

**文件**：`~/service/WikiIndexService.java`（新建）

**职责**：扫描 `llm-wiki/` 下的 Markdown 页面，切块 + 嵌入 + 写入 Milvus；提供检索能力（相似度检索 + 元数据过滤）。

**实现要点**：
- 读取 `llm-wiki/` 全部 `.md` 文件 → 解析 frontmatter（`MarkdownUtils`）→ 构造 Spring AI `Document`（metadata 含 `wiki_page_id/title/part_number/source_file/file_name/file_path`）。
- 用 Spring AI `TokenTextSplitter`（按 `chunkSize` 配置）切块。
- 通过 `VectorStore`（Spring AI 自动配置的 MilvusVectorStore）`add(documents)` 写入。
- 删除旧数据：按 `knowledge_base_id` metadata 过滤删除，避免重复写入。
- 提供 `similaritySearch(question, topK, fileNameFilter)` 与 `similaritySearchByPart(question, partNumber, topK)` 方法。
- **详细日志**：扫描到的 Wiki 页数、切块数、写入 Milvus 耗时与条数、删除旧数据条数、检索结果数与每条 score/文件名/预览。

**依赖**：`VectorStore`（Spring AI Milvus starter 自动注入）、`EmbeddingModel`（自动注入，`add` 时自动嵌入）。

### 模块 3：摄取编排服务

**文件**：`~/service/WikiIngestService.java`（新建）

**职责**：编排「加载 PDF → manifest 判断 → 编译 Wiki → 索引 → 写清单」全流程，对应原 `index_persistence.build_and_persist_index` + `web.init_runtime`。

**实现要点**：
- `ingest(boolean rebuild)`：
  1. `StandardDocumentLoader.loadAll()` 加载 7 份 PDF。
  2. 若 `rebuild=false` 且 `WikiManifestService.sourcesUnchanged(documents)` 返回 true → 跳过编译，仅扫描现有 Wiki 页入索引（返回 `WikiIngestResult.skipped=true`）。
  3. 否则：清空 `llm-wiki/` → `WikiGeneratorService.generate()` 编译 → `WikiIndexService.indexWikiPages()` 索引 → `WikiManifestService.write()` 写清单。
  4. 追加 `log.md` 操作记录。
- 返回 `WikiIngestResult`（状态、PDF 数、Wiki 页数、索引 chunk 数、是否跳过）。
- **详细日志**：每步骤耗时、跳过原因、重建标志。

**依赖**：`StandardDocumentLoader`、`WikiGeneratorService`、`WikiIndexService`、`WikiManifestService`、`QualityWikiProperties`。

### 模块 4：查询服务（RAG 问答 + 来源追踪）

**文件**：`~/service/QueryService.java`（新建）、`~/service/SourceTracker.java`（新建）

**QueryService 职责**：检索 Wiki + ChatClient 合成答案 + 来源追踪。对应原 `query_engine` + `web.quickstart`。

**实现要点**：
- `ask(question, topK)`：
  1. `WikiIndexService.similaritySearch(question, topK, null)` 检索 Wiki chunk。
  2. 拼装上下文（含来源标注）+ system prompt（强调按 Wiki 知识作答、标注来源）+ 用户问题。
  3. `ChatClient.prompt()` 调用 LLM 合成答案。
  4. `SourceTracker.toSourceRefs(results)` 把检索结果转为 `SourceRef` 列表（Wiki 页面 ID/标题 + 原 PDF 文件名 + 部分编号 + 页码 + score + 预览）。
  5. 返回 `AnswerResponse(answer, sources)`。
- **详细日志**：问题摘要、检索条数、LLM 模型、答案长度、来源文件清单。

**SourceTracker 职责**：把 Spring AI `Document` 检索结果（带 score）转为 `SourceRef`，回溯到原 PDF 页码/部分。对应原 `source_tracker`。

### 模块 5：检索服务（纯检索 + 元数据过滤）

**文件**：`~/service/RetrieveService.java`（新建）

**职责**：不调用 LLM 的纯向量检索，支持按文件名/部分编号过滤。对应原 `metadata_filter.retrieve/retrieve_by_part`。

**实现要点**：
- `retrieve(question, topK, fileName)`：`WikiIndexService.similaritySearch` + 可选 `file_name` 过滤 → `SourceRef` 列表。
- `retrieveByPart(question, partNumber, topK)`：按 `part_number` metadata 过滤（Spring AI `SearchRequest.filterExpression`）→ `SourceRef` 列表。
- **详细日志**：过滤条件、候选数、命中数、每条 score。

### 模块 6：总结服务

**文件**：`~/service/SummaryService.java`（新建）

**职责**：遍历全部 Wiki 页面做归纳。对应原 `summary_engine`。

**实现要点**：
- `summarize(question)`：读取全部 Wiki 页 Markdown 正文 → 拼装为长上下文 → `ChatClient` 调用 LLM 做 tree-summarize 风格归纳 → 返回答案。
- Wiki 页面已是结构化摘要，上下文比原始 PDF 更紧凑，单次 LLM 调用通常足够；超长时按部分分批再合并。
- **详细日志**：参与总结的页数、总字符数、LLM 耗时。

### 模块 7：方案意图识别 + 方案生成

**文件**：`~/service/SchemeIntentService.java`（新建）、`~/service/SchemeGeneratorService.java`（新建）

**SchemeIntentService 职责**：轻量 LLM 意图识别，判断用户输入是否为真实质检方案要求。对应原 `scheme_intent`。

**实现要点**：
- `recognize(requirement)`：注入 `CheckItemCatalog.formatForPrompt()` 作为能力域参照 → ChatClient + 结构化输出（Spring AI `BeanOutputConverter<IntentResult>`）→ 返回 `isQualityRequirement/reason/suggestion`。
- 异常兜底：LLM 失败时默认放行（`isQualityRequirement=true`），保证主流程可用。
- **详细日志**：入参摘要、LLM 耗时、判定结果、reason。

**SchemeGeneratorService 职责**：自然语言 → 结构化质检方案。对应原 `scheme_generator`。

**实现要点**：
- `generate(requirement, contextTopK)`：
  1. `WikiIndexService.similaritySearch(requirement, contextTopK, null)` 检索 Wiki 规范上下文。
  2. 拼装 prompt（规范上下文 + `CheckItemCatalog.formatForPrompt()` 检查项清单 + 用户需求 + 输出规则）。
  3. `ChatClient` + `BeanOutputConverter<QualitySchemeResponse>` 结构化输出。
  4. **白名单校验**：逐项校验 `checkCode` ∈ `CheckItemCatalog`；非法项过滤并记录；用清单标准 `checkName` 覆盖模型输出；补齐缺失参数为 null。
  5. 返回 `QualitySchemeResponse`。
- **详细日志**：检索上下文条数、LLM 原始检查项数、合法项数、被过滤非法 code。

### 模块 8：REST 控制器

**文件**：
- `~/controller/HealthController.java`（新建）
- `~/controller/WikiController.java`（新建）
- `~/controller/QueryController.java`（新建）
- `~/controller/SchemeController.java`（新建）

**HealthController**：`GET /api/health` —— 返回服务状态、知识库 ID、PDF 清单、Wiki 页数、Milvus 连接、collection 数据状态。

**WikiController**：
- `POST /api/wiki/ingest?rebuild=false` —— 触发摄取/重建，返回 `WikiIngestResult`。
- `GET /api/wiki/pages` —— 返回 `List<WikiPageInfo>`（扫描 `llm-wiki/` 解析 frontmatter）。
- `GET /api/wiki/pages/{id}` —— 返回 `WikiPageDetail`（页面元信息 + Markdown 内容）。

**QueryController**（对应原 web 路由）：
- `POST /api/quickstart` —— RAG 问答，返回 `AnswerResponse`。
- `POST /api/retrieve` —— 纯检索，返回 `RetrieveResponse`。
- `POST /api/retrieve/part` —— 按部分检索，返回 `RetrieveResponse`。
- `POST /api/summary` —— 全文总结，返回 `{answer}`。
- `POST /api/stream` —— SSE 流式问答（`SseEmitter` / `Flux<ServerSentEvent>`）。
- `POST /api/async` —— 异步问答（与 quickstart 一致，保留兼容旧前端）。

**SchemeController**（对应原 scheme_api）：
- `GET /api/scheme/check-items` —— 返回检查项清单。
- `POST /api/scheme/generate` —— 意图识别 + 方案生成，返回 `QualitySchemeResponse` 或 `{status:"rejected", suggestion}`。

**所有控制器**：详细入参日志、异常处理（400 空输入、503 未就绪、500 LLM 失败）、`com.tudou.agent.wiki` 包 DEBUG 日志。

### 模块 9：静态前端

**文件**：`src/main/resources/static/index.html`、`app.js`、`style.css`（新建）

**职责**：多面板 Web 页面，参考原 Python 版前端结构，适配 LLM Wiki 新接口。

**面板**：
- RAG 问答（问题 + topK → 答案 + 来源列表，来源展示 Wiki 页 + 原 PDF + 部分编号）
- 向量检索（问题 + topK + 文件名过滤 → 来源列表）
- 按部分检索（问题 + 部分编号 + topK）
- 全文总结
- 流式回答（SSE 逐 token 显示）
- 方案编排（需求文本 → 意图识别 → 结构化方案展示）
- Wiki 浏览（页面列表 + 详情查看 + 摄取/重建按钮）
- 使用说明

**静态资源托管**：Spring Boot 默认从 `classpath:/static/` 托管，无需额外配置。

### 模块 10：AGENTS.md 规则文件

**文件**：`llm-wiki/AGENTS.md`（首次摄取时由 WikiGeneratorService 生成，可手动编辑）

**职责**：LLM Wiki 第三层规则文件，定义：
- Wiki 目录结构与分类标准（sources/topics）
- frontmatter 字段规范（title/summary/part_number/source_file/source_sha256/category）
- 更新规则（新增 PDF 时如何融入、如何更新交叉引用）
- 矛盾处理逻辑（新旧条款冲突时以新版为准并标注）
- 交叉链接约定（`[[]]` 内链语法）

### 模块 11：启动编排与配置微调

**文件**：
- `~/config/WikiRuntimeInitializer.java`（新建）
- `application.yml`（微调）
- `pom.xml`（无变更，依赖已齐全）

**WikiRuntimeInitializer**：实现 `ApplicationRunner`，启动时若 `quality.wiki.auto-ingest-on-startup=true` 则自动触发 `WikiIngestService.ingest(false)`；否则仅校验 Wiki 目录是否存在并打印提示。对应原 `web._startup`。

**application.yml 微调**：补充静态资源与日志配置（静态资源 Spring Boot 默认已托管，仅需确认日志级别）。

---

## 五、实施顺序

按依赖关系分层推进，每层可独立编译验证：

1. **底层服务**：WikiGeneratorService → WikiIndexService → WikiIngestService（摄取链路）
2. **查询层**：SourceTracker → QueryService → RetrieveService → SummaryService
3. **编排层**：SchemeIntentService → SchemeGeneratorService
4. **接口层**：4 个 Controller + WikiRuntimeInitializer
5. **前端**：index.html / app.js / style.css
6. **联调验证**：摄取 → 问答 → 检索 → 总结 → 方案编排 → 流式 → 前端

---

## 六、关键设计决策与假设

### 决策
1. **保留全部现有 Java 代码**：经审查，骨架设计精良（三层目录、record 不可变模型、幂等 manifest、检查项白名单、文本清洗工具），与 LLM Wiki 范式完全契合，无需删除。
2. **索引对象升级为 Wiki 页面**：原 RAG 直接索引原始 PDF 切块；本系统索引 LLM 编译后的 Wiki Markdown 切块。这是 LLM Wiki 范式的核心改进——查询命中结构化知识而非原始片段。
3. **Wiki 生成含降级策略**：`llm-generation-enabled` 关闭或 LLM 失败时，用 `TextUtils.extractRequirementLines` 抽取式生成可调试 Markdown，保证无 API Key 也能联调链路。
4. **来源追踪双重溯源**：`SourceRef` 同时携带 Wiki 页面信息（pageId/title）和原始 PDF 信息（fileName/partNumber/pageNumber），符合「Wiki 答案可回溯到 PDF 事实来源」。
5. **方案生成白名单二次校验**：即使 LLM 幻觉产生非法 checkCode，服务端用 `CheckItemCatalog` 过滤并补齐缺失参数，保证下游可执行。

### 假设
- Milvus（`milvus-dev1.e-tudou.com:19530`，database=`kernel_data_platform`）可访问；不可访问时摄取会失败并报错。
- OpenAI-compatible 模型网关可用且密钥已配置；不可用时 Wiki 生成降级为抽取式，问答/方案生成会失败。
- 7 份 PDF 文件名遵循「第N部分 名称.pdf」格式（`StandardFileNameParser` 依赖此规则）。
- 首次运行需手动调用 `POST /api/wiki/ingest` 或设置 `auto-ingest-on-startup=true` 完成编译。

---

## 七、验证步骤

1. **编译验证**：`mvn clean compile` 通过，无编译错误。
2. **启动验证**：`mvn spring-boot:run`，应用启动无异常，`GET /api/health` 返回 200。
3. **摄取验证**：`POST /api/wiki/ingest`，检查：
   - `llm-wiki/` 下生成 7 份来源页 + 主题页 + INDEX.md + log.md + AGENTS.md
   - `storage/wiki-manifest.json` 写入正确
   - Milvus collection 写入 chunk 数据
   - 二次调用返回 `skipped=true`
4. **问答验证**：`POST /api/quickstart`（问题"检测点数据如何编号？"）返回答案 + 来源（含 Wiki 页 ID 和原 PDF 文件名）。
5. **检索验证**：`POST /api/retrieve`（带 file_name 过滤）和 `POST /api/retrieve/part`（part_number=2）返回正确范围结果。
6. **总结验证**：`POST /api/summary`（"总结时空数据规范核心内容"）返回归纳文本。
7. **方案验证**：
   - `GET /api/scheme/check-items` 返回 28 项。
   - `POST /api/scheme/generate`（"检测点坐标精度不超过0.5米，编号唯一"）返回结构化方案，checkCode 均在白名单内。
   - 输入"你好"返回 `{status:"rejected", suggestion}`。
8. **流式验证**：`POST /api/stream` SSE 逐 token 推送。
9. **前端验证**：浏览器打开 `http://localhost:8080/`，各面板功能正常，来源展示 Wiki 页 + PDF 双重溯源。
10. **日志验证**：`com.tudou.agent.wiki` DEBUG 日志含入参摘要、过程耗时、检索 score、降级原因等调试信息。

---

## 八、交付物清单

新建 Java 文件（11 个）：
- `~/service/WikiGeneratorService.java`
- `~/service/WikiIndexService.java`
- `~/service/WikiIngestService.java`
- `~/service/QueryService.java`
- `~/service/SourceTracker.java`
- `~/service/RetrieveService.java`
- `~/service/SummaryService.java`
- `~/service/SchemeIntentService.java`
- `~/service/SchemeGeneratorService.java`
- `~/config/WikiRuntimeInitializer.java`
- `~/controller/HealthController.java`、`WikiController.java`、`QueryController.java`、`SchemeController.java`（4 个）

新建资源文件（4 个）：
- `src/main/resources/static/index.html`、`app.js`、`style.css`
- `llm-wiki/AGENTS.md`（运行时生成）

辅助 DTO（如结构化输出需要的内部 record，按需新建于 `~/dto/`）。

现有文件无删除；`application.yml` 仅微调日志/静态资源确认。
