# ai-rag 微服务架构设计文档

| 项 | 内容 |
|---|---|
| 文档版本 | v1.0 |
| 编写日期 | 2026-12-08 |
| 适用范围 | `D:\workplace\MyAiLearn` 全工程 |
| 关联文档 | `MICROSERVICES.md`（部署速查）、`CODE_REVIEW.md`（审查整改 + 实测记录） |

---

## 1. 背景与目标

### 1.1 背景

项目最初是**单体 Spring Boot 应用**，把文档入库、向量索引、检索、问答编排、Agent、评测、前端页面全部打包在一个 jar 里。随着功能增长，暴露出三个核心问题：

1. **数据归属不清**：问答服务直接读写向量索引，评测服务直接调本地检索实现，各方都碰同一份数据，改动互相牵连。
2. **无法独立演进**：任一模块改动都要整体重新构建、整体重启。
3. **横切关注点重复**：CORS、静态资源、鉴权入口等在单体里和业务逻辑耦合。

### 1.2 重构目标

- 按**数据归属**拆分服务，一份数据只有一个写入方。
- 保持**前端零改动**：页面路径、API 路径全部不变。
- 保持**业务行为一致**：检索流水线、Agent 实现、评测方法原样迁移，只改数据获取方式。
- 建立**标准开发分层**：Controller → Service 接口 → ServiceImpl → Mapper → DB，消除 JdbcTemplate 手写 SQL。

### 1.3 非目标

- 不引入注册中心、配置中心、分布式事务、消息队列——服务数量少、部署在同一台机器，用静态路由 + 同步 RPC 足够，避免过度设计。
- 不改变原有算法逻辑与提示词。

---

## 2. 架构总览

### 2.1 总体架构图

```mermaid
flowchart TB
    Browser[浏览器 / 前端静态页]

    subgraph GW[api-gateway :8080]
        G1[静态资源托管]
        G2[路径路由 + CORS]
    end

    subgraph KS[knowledge-service :8081]
        K1[Ingest 入库/切分/向量化]
        K2[HybridRetriever 检索]
        K3[Rerank / BM25]
        K4[KbCategory 分类]
        K5[RpcController]
    end

    subgraph CS[chat-service :8082]
        C1[ChatController SSE]
        C2[RagChatService 编排]
        C3[ReAct / FunctionCalling Agent]
        C4[Prompt / Trace]
        C5[KnowledgeClient]
    end

    subgraph CUS[customer-service :8084]
        U1[客服配置 / 快捷问题]
        U2[转人工工单]
        U3[满意度评价]
        U4[服务统计]
    end

    subgraph ES[eval-service :8083]
        E1[消融评测]
        E2[Agent 对照 / 判卷]
        E3[ChatRpcClient]
    end

    DBK[(knowledgeService 库<br/>业务表 + 向量表)]
    DBC[(chatService 库<br/>会话/trace/反馈)]
    DBU[(customerService 库<br/>工单/满意度)]

    Browser --> GW
    G2 -->|/api/kb/**| KS
    G2 -->|/api/chat/** /api/agent/**<br/>/api/prompt/** /api/trace/**| CS
    G2 -->|/api/cs/**| CUS
    G2 -->|/api/eval/**| ES

    C5 -->|/internal/retrieve 等| K5
    E3 -->|/internal/ask 等| CS
    U1 -->|分类 id 解析| KS

    KS --> DBK
    CS --> DBC
    CUS --> DBU

    classDef db fill:#e8f0fe,stroke:#4285f4
    class DBK,DBC,DBU db
```

### 2.2 服务划分与端口

| 服务 | 端口 | 核心职责 | 数据归属 |
|---|---|---|---|
| `api-gateway` | 8080 | 静态页面托管、路径路由聚合、全局 CORS | 无状态 |
| `knowledge-service` | 8081 | 文档入库、结构化切分、向量化、混合检索、重排、分类管理、范围解析 | `knowledgeService` 库（**唯一写入方**） |
| `chat-service` | 8082 | 问答编排（路由/改写/召回/装配/生成）、ReAct Agent、Function Calling Agent、Prompt、Trace | `chatService` 库 |
| `customer-service` | 8084 | 客服流程：欢迎话术与快捷问题、转人工工单、满意度评价、服务统计 | `customerService` 库 |
| `eval-service` | 8083 | 四组消融评测、Agent 对照、判卷、报告生成 | 无状态，走 RPC |
| `common` | — | 跨服务 DTO 与错误契约 | 无状态，jar 依赖 |

### 2.3 核心设计原则

1. **数据归属单一**：只有 knowledge-service 读写向量索引与切片表；其它服务绝不直接碰这些表，全部通过 RPC 取数。这从根本上避免了"多服务抢写同一份索引"的一致性问题。
2. **静态路由而非注册中心**：服务少、同机部署，Gateway 用固定 URI 路由，省去中心化组件的运维成本。
3. **API 兼容**：网关按原单体路径路由，前端无需任何改动。
4. **版本统一**：父 POM 用 BOM 统一管理 Spring Boot / Spring AI / Spring Cloud / MyBatis-Plus 版本。

---

## 3. 服务详细设计

### 3.1 api-gateway（8080）

- **技术栈**：Spring Cloud Gateway Server WebFlux（响应式），非阻塞。
- **静态资源**：`classpath:/static/`，即原单体前端页面，原样复制。
- **路由表**：

  | 路由 ID | 目标服务 | 路径谓词 |
  |---|---|---|
  | `chat-service` | `http://localhost:8082` | `/api/chat/**`、`/api/agent/**`、`/api/prompt/**`、`/api/trace/**` |
  | `customer-service` | `http://localhost:8084` | `/api/cs/**` |
  | `eval-service` | `http://localhost:8083` | `/api/eval/**` |
  | `knowledge-service` | `http://localhost:8081` | `/api/kb/**` |

- **CORS**：`global-cors` 对所有路径放行（origin/method/header 均为 `*`），保持单体时期行为。
- **SSE 透传**：网关为响应式，问答/Agent 的 `text/event-stream` 可原样透传，无需特殊配置。

### 3.2 knowledge-service（8081）

原项目主体改造而来，是**唯一的数据持有者**。

**核心能力**：
- 入库：解析 → 结构化切分（chunk-size 800 / overlap 350）→ embedding（`BAAI/bge-m3`，1024 维）→ 写入向量库 + `knowledgeService_chunks` 事实表。
- 检索：向量检索 + BM25 + RRF 融合 + 相对过滤 + 重排（可开关）。
- 增量依据：`knowledgeService_sources` 记录 hash / 片数 / chunk id 列表。
- 分类：标签式（非目录树），`knowledgeService_categories` + `knowledgeService_doc_categories`。
- 范围解析：把聊天侧传来的 sources / categoryId 翻译成文档名。

**内部 RPC 契约**（`/internal/*`，供 chat / eval 调用）：

| 方法 | 路径 | 用途 |
|---|---|---|
| POST | `/internal/retrieve` | 向量 + 混合检索 |
| POST | `/internal/keyword` | BM25 关键词检索 |
| POST | `/internal/scope/resolve` | 范围解析 |
| GET | `/internal/documents` | 文档列表 |
| GET | `/internal/stats` | 入库统计 |
| GET | `/internal/chunks`、`/internal/chunks/{id}` | 切片明细 |
| GET/POST | `/internal/flags` | 运行期开关（hybrid / rerank 等） |

**关键组件**：`IngestService`、`IngestTaskService`、`IndexStore`、`KbCategoryStore`、`RerankService`、`HybridRetriever`、`Bm25Index`。

### 3.3 chat-service（8082）

**核心能力**：
- 问答编排：路由 → 改写 → 检索 → 上下文装配 → 生成，SSE 流式输出（`citations → token → done` 事件）。
- Agent：ReAct 与 Function Calling 两套实现，工具集 `get_chunk` / `doc_stats` / `list_documents` / `search_kb`。
- Prompt 模板：9 个内置模板，启动时不覆盖已存在文件。
- Trace：问答步骤耗时落库，供 `/api/trace/recent` 查询。

**内部 RPC 契约**（`/internal/*`，供 eval 调用）：

| 方法 | 路径 | 用途 |
|---|---|---|
| POST | `/internal/ask` | 拿完整答案（非流式） |
| POST | `/internal/agent/solve` | Agent 求解 |
| GET/POST | `/internal/flags` | 运行期开关 |

**关键组件**：`RagChatService`、`ConversationStore`、`TraceWriter`、`KnowledgeClient`、`ReActAgent`、`FunctionCallingAgent`、`Router`、`QueryRewriter`、`QueryExpander`、`ContextAssembler`、`FaithfulnessJudge`。

**数据行为变化**：`ConversationStore` 从内存 `ConcurrentHashMap` 改为 `chatService_messages` 表（重启不丢会话，仍只保留最近 6 轮 / 12 条）；`TraceWriter` 从 JSONL 文件改为 `chatService_traces` 表。

**慢模型适配（2026-12-09）**：内网 7B 单题 1~2 分钟，于是加了两层"不花模型时间"的机制：

| 机制 | 位置 | 规则 |
|---|---|---|
| 库外拒答 | `RagChatServiceImpl` 第 1.2 步 | 向量 top < `min-similarity` 且 BM25 top < `min-bm25` → 不调模型，直接回拒答话术，`verify.refusal=1`（前端挂转人工） |
| 答案缓存 | `AnswerCacheService` + `chatService_answer_cache` | 仅当请求已收敛到某批文档（客服分类）；key=sha256(文档范围+归一化问题)，`kb_version` 取 knowledge `/internal/version`（源 hash 摘要），一改语料即失效；只缓存"有引用且未拒答"的答案 |

配套接口：`POST /api/chat/cache/warm`（{categoryId, questions[]}，后台串行预热）、`GET /api/chat/cache/stats`、`DELETE /api/chat/cache?categoryId=`。

### 3.4 eval-service（8083）

- 评测执行层改为 RPC 调用 chat-service，保证"评测量到的就是线上跑的"。
- 保留四组消融、Agent 对照、三向对照、多跳评测与判卷逻辑。
- 通过 `ChatRpcClient` 调 `/internal/ask`、`/internal/agent/solve`、`/internal/flags`。

### 3.5 customer-service（8084）

把"问答能力"包装成"客服流程"，不重复实现 RAG。

- **服务边界**：不检索、不调模型。问答仍由前端直连 `/api/chat/stream`，只多传 `categoryId`（客服语料）收敛范围；本服务只负责话术、工单、评价、统计。
- **接口**：

  | 方法 | 路径 | 用途 | 依赖模型 |
  |---|---|---|---|
  | GET | `/api/cs/bootstrap` | 品牌话术、欢迎语、8 条快捷问题、客服语料分类 id、在线状态、今日工单数 | 否 |
  | POST | `/api/cs/transfer` | 转人工：落工单，返回 `GD+日期+流水` 工单号、排队号 | 否 |
  | GET | `/api/cs/tickets?conversationId=` | 按会话查最近 10 条工单 | 否 |
  | POST | `/api/cs/feedback` | 会话满意度：1—5 星 + 标签 + 文字 | 否 |
  | GET | `/api/cs/stats` | 工单量、排队数、满意度均值与分布 | 否 |
  | GET | `/api/cs/health` | 就绪探针 | 否 |

- **分类 id 不写死**：启动/请求时按分类名（`app.cs.category-name`，默认"客服语料"）向 knowledge-service 的 `/api/kb/categories` 解析，重建库后自动跟随。解析失败只降级为全库范围并告警，不让首屏打不开。
- **在线判定**：`app.cs.service-start/end`（默认 08:00—22:00）。非服务时间提交转人工，工单状态落 `OFFLINE`，文案改为"已登记、次日 10:00 前回电"。
- **工单号并发**：当日计数 +1 生成，撞唯一键则 +1 重试（最多 5 次）。这个量级不值得引入序列。
- **前端**：`/cs.html` + `/css/cs.css` + `/js/cs.js`，三栏布局（客服信息/快捷服务/会话记录/工单 ｜ 会话 ｜ 常见问题/服务承诺/转人工）。兜底判断用 `verify.refusal` 或 citations 为空，命中即挂"没查到依据 + 转人工"卡片，不依赖提示词。

### 3.6 common 模块

10 个跨服务 DTO：`RetrieveRequest/Response`、`AskRequest/Response`、`ScopeRequest/Response`、`AgentSolveRequest/Response`、`HitDto`、`CitationDto`、`ApiError`。所有服务以 jar 依赖方式引入，避免 DTO 定义漂移。

---

## 4. 数据架构

### 4.1 分库设计

采用**按服务分库**（非单库多前缀），符合微服务数据隔离原则：

| 数据库 | 归属服务 | 表 |
|---|---|---|
| `knowledgeService` | knowledge-service | `knowledgeService_chunks`、`knowledgeService_sources`、`knowledgeService_categories`、`knowledgeService_doc_categories`、向量表 `knowledgeService_vector_store` |
| `chatService` | chat-service | `chatService_messages`、`chatService_traces`、`chatService_feedback`、`chatService_answer_cache` |
| `customerService` | customer-service | `customerService_tickets`、`customerService_feedback` |

**命名规范**：表名与 Java 包名统一使用驼峰 `xxxService_` 前缀，PostgreSQL 中用双引号保留大小写。例外：向量表 `knowledgeService_vector_store` 由 Spring AI 原样拼进 SQL（不加引号），实际物理表被折叠为小写 `knowledgeservice_vector_store`，读写用同一字符串，自洽可用。

### 4.2 表说明

| 表 | 关键字段 | 说明 |
|---|---|---|
| `knowledgeService_chunks` | id / source / seq / text | 切片正文，**事实来源**（向量库不可枚举，删文档/统计/BM25 都靠它） |
| `knowledgeService_sources` | source / hash / chunks / ids / updated_at | 增量入库依据；ids 用 JSON 字符串避免 JDBC 数组跨连接问题 |
| `knowledgeService_categories` | id / name / created_at | 标签式分类，name 唯一 |
| `knowledgeService_doc_categories` | doc_name / category_id | 文档到分类的归属，外键级联删除 |
| `chatService_messages` | conversation_id / role / content / created_at | 会话记忆，按 conversation_id 建索引 |
| `chatService_traces` | id / question / steps(jsonb) / total_ms / created_at | 问答 trace；steps 用自定义 `JsonbStringTypeHandler` 写入 |
| `chatService_answer_cache` | cache_key / scope_key / question / answer / citations / kb_version / hit_count | 客服固定问题答案缓存；唯一键 (cache_key, kb_version)，版本变即失效 |
| `chatService_feedback` | trace_id / helpful | 备用，前端反馈目前仍用 localStorage |
| `customerService_tickets` | ticket_no / conversation_id / topic / status / queue_no | 转人工工单；ticket_no 唯一，状态 WAITING/OFFLINE |
| `customerService_feedback` | conversation_id / score / tags / comment | 会话级满意度，score 有 1—5 的 CHECK 约束（与回答级赞踩分开） |

DDL 按库拆成两份（**不要**再把两份混在一个脚本里跑，否则另一个服务启动后找不到表）：

| 脚本 | 目标库 | 内容 |
|---|---|---|
| `sql/knowledge-schema.sql` | `knowledgeService` | pgvector 扩展 + 4 张 knowledge 表；向量表由 Spring AI `initialize-schema` 建 |
| `sql/chat-schema.sql` | `chatService` | 4 张 chat 表（含答案缓存）；`chatService_traces` 用 `ADD COLUMN IF NOT EXISTS` 兼容已建库 |

`sql/schema.sql` 已改为纯说明入口（不再执行 DDL）。一键初始化：`$env:PGPASSWORD='...'; .\sql\db-setup.ps1`，
脚本会自动探测 PostgreSQL 版本目录（不再写死 PG17）、建两个库、装扩展、跑两份 DDL 并做验证。

### 4.3 数据访问规范

- **统一 MyBatis-Plus 3.5.19**，已移除全部 JdbcTemplate 手写 SQL。
- Entity：`@TableName` + Lombok；Mapper 继承 `BaseMapper<Entity>`，复杂 SQL 用注解。
- `map-underscore-to-camel-case: true`；mapper XML 目录预留，当前 SQL 全用注解。
- 数据源配置：`DB_URL` / `DB_USER` / `DB_PASSWORD` 环境变量注入；JDBC URL 带 `sslmode=disable` 规避本地 SSL 协商问题；**配置文件不含明文密码**。
- `start-all.ps1` 按服务循环注入不同 `DB_URL`（无库的服务会把 `DB_URL` 显式清掉，避免继承上一个服务的值），
  并在启动前从 `config/secrets.env` 补齐环境变量（已设置的变量优先，不覆盖）。
- **所有模型密钥只走环境变量**：`DEEPSEEK_API_KEY`、`SILICONFLOW_API_KEY`。yml 里写 `${VAR}` 且不给默认值，
  缺了就在启动阶段报 "Could not resolve placeholder"，而不是等到第一次问答才 401。
  knowledge-service 的依赖里已去掉 openai starter（换 `spring-ai-openai`），
  因此它**不需要** `DEEPSEEK_API_KEY`——它本来就没有对话模型。

---

## 5. 代码分层规范

所有服务统一采用四层结构，依赖接口而非实现：

| 层 | 命名 | 职责 |
|---|---|---|
| Controller | `XxxController` | 参数校验、路由分发，只依赖 Service 接口，构造器注入 |
| Service 接口 | `XxxService` / `XxxStore` | 业务契约 + 内部 record DTO |
| Service 实现 | `XxxServiceImpl` / `XxxStoreImpl` | `@Service` / `@Repository`，实现接口 |
| Mapper | `XxxMapper extends BaseMapper<Entity>` | 数据访问 |
| 实体 | `entity` 包 | Lombok + `@TableName` |

**接口化清单（9 组）**：
- knowledge：`IngestService`、`IngestTaskService`、`RerankService`、`IndexStore`、`KbCategoryStore`
- chat：`RagChatService`、`ConversationStore`、`TraceWriter`
- eval：`EvalService`

**包命名**：`com.example.airag.<serviceName>`，数据域名与包名、表名三者一致（`knowledgeService`、`chatService`）。

---

## 6. 技术选型

| 领域 | 选型 | 版本 | 理由 |
|---|---|---|---|
| 运行时 | JDK | 21 | 虚拟线程、record、现代语法 |
| 框架 | Spring Boot | 3.5.15 | 基线 |
| AI | Spring AI | 1.0.9 | 统一模型抽象、PgVectorStore |
| 网关 | Spring Cloud Gateway | 4.3.5（随 Cloud 2025.0.3） | 响应式、SSE 透传 |
| ORM | MyBatis-Plus | 3.5.19 | BaseMapper + 注解 SQL，轻量 |
| 数据库 | PostgreSQL | 19（当前环境） | pgvector、JSONB、全文检索 |
| 向量 | pgvector | 0.8.6（已安装） | HNSW 索引、余弦距离 |
| 构建 | Maven 多模块 | 3.9.x | 父子 POM、BOM 统一版本 |

> 说明：最初规划为 PostgreSQL 17 + 单库 `ai_rag`，实际部署环境为 PG19 + 按服务分库，本文档以**实际状态**为准。

---

## 7. 关键设计决策与权衡

| 决策 | 备选方案 | 选择理由 |
|---|---|---|
| 只有 knowledge-service 碰向量库 | 各服务各自访问 | 避免多服务抢写索引；数据归属清晰 |
| 静态路由，无注册中心 | Nacos / Eureka | 服务少、同机部署，静态配置足够 |
| 同步 HTTP RPC，无 MQ | Kafka / RabbitMQ | 无异步削峰需求；链路简单可观测 |
| 按服务分库 | 单库多前缀 | 数据隔离更彻底，符合微服务原则 |
| 保留原有检索/Agent/评测算法 | 重写 | 降低行为漂移风险，回归测试成本最小 |
| Controller 直接调 Service 接口 | 加 Facade 层 | 服务规模小，避免冗余分层 |
| JdbcTemplate → MyBatis-Plus | JPA | 注解 SQL 可控，迁移成本低 |

---

## 8. 部署与运维

### 8.1 构建

```bash
mvn clean package -DskipTests
```

> 注意：若服务正在运行占用 jar，需先停止对应进程；修改 `src/main/resources` 下任何配置后，**必须重新打包**才会生效。

### 8.2 启动 / 停止

```powershell
# 0) 起数据库：本机已恢复成 Windows 服务 postgresql-x64-19（Automatic，开机自启）
#    下面这条只做探活，已在跑就直接返回；服务停了且当前非管理员时，会走 D:\pg19 二进制兜底起库
.\scripts\db-start.ps1
.\scripts\db-start.ps1 -CheckOnly   # 只体检不启动
.\scripts\db-stop.ps1               # 停止数据库

# 1) 首次：初始化数据库（自动探测 PG 版本，建 2 个库 + 扩展 + 表）
$env:PGPASSWORD = '<密码>'
.\sql\db-setup.ps1

# 2) 把 DB_PASSWORD 与模型密钥写进 config/secrets.env（该文件已被 .gitignore 忽略）

# 3) 打包并启动（脚本会自动读 secrets.env、按依赖顺序起、逐个等就绪）
mvn clean package -DskipTests
.\scripts\start-all.ps1
.\scripts\stop-all.ps1        # 停止全部

# 4) 冒烟（12 条用例；失败项会打印原因，退出码 1）
.\scripts\smoke-test.ps1
```

日志位于 `logs\<service>.out.log` / `.err.log`；PID 记录在 `logs\pids.json`。

> `start-all.ps1` 会先校验 `DB_PASSWORD`、探测端口占用、逐个服务轮询就绪接口（knowledge 最多 240s，因为要等自动入库）。
> 任何一个服务起不来就中止并打印它的日志尾部，不会再出现"四个进程都报了启动、其实三个是死的"。

### 8.3 环境变量

| 变量 | 用途 | 默认值 |
|---|---|---|
| `DB_PASSWORD` | 数据库密码 | **无默认，必须设置**（建议写 `config/secrets.env`） |
| `DB_USER` | 数据库用户 | `postgres` |
| `DB_URL` | 数据库连接（脚本按服务注入） | 各服务 yml 内分库默认 |
| `DEEPSEEK_API_KEY` | 对话模型（chat / eval）云端 key | **无默认**，由 `config/secrets.env` 注入；**当前 key 已 401 失效**，仅保留给切回云端时用 |
| `CHAT_BASE_URL` | 对话模型地址 | `https://api.deepseek.com`；内网设为 `http://127.0.0.1:11434`（**不带 `/v1`**） |
| `CHAT_MODEL` | 对话模型名 | `deepseek-chat`；内网 `deepseek-7b` / `deepseek-local` / `qwen3:4b` |
| `CHAT_API_KEY` | 对话模型密钥 | 取 `DEEPSEEK_API_KEY`；内网填 `sk-local`（Ollama 不校验） |
| `CHAT_MAX_TOKENS` | 单次生成上限 | `2048`（低于 1024 时 R1 蒸馏模型的思考过程会把正文吃光） |
| `CHAT_CTX_BUDGET` | 喂模型的上下文字符预算 | `3000`，内网设 `1800`，慢机器设 `600` |
| `CHAT_CHUNK_BUDGET` | 单片字符上限（0=不限） | `0`，慢机器设 `300`（600 预算下两片各 300） |
| `CHAT_MIN_SIMILARITY` | 库外判定：向量分低于此值且 BM25 未达标即拒答 | `0.0`（关闭），内网设 `0.60` |
| `CHAT_MIN_BM25` | 库外判定的 BM25 豁免线 | `6.0` |
| `CHAT_EXPAND_ENABLED` | 空召回时是否换说法重查（要多一次模型调用） | `true`，本地小模型设 `false` |
| `CHAT_CACHE_ENABLED` / `CHAT_CACHE_TTL_MINUTES` | 客服固定问题答案缓存开关 / TTL | `true` / `1440` |
| `CHAT_RPC_TIMEOUT` / `EVAL_RPC_TIMEOUT` | chat 的 `/internal/ask` 等待 / eval 调 chat 的等待（秒） | `120` / `180`，内网 `240` / `300` |
| `CHAT_AGENT_STEP_TIMEOUT` | ReAct 单步 LLM 超时（秒） | `30`，内网 `120` |
| `SILICONFLOW_API_KEY` | embedding / rerank（knowledge） | **无默认**，由 `config/secrets.env` 注入 |
| `KB_HOME` | 知识库数据根目录 | `D:/file/konwledge` |
| `AUTO_INGEST` | 启动时扫描 docs 目录增量入库 | `true` |

> 密钥已从 yml 全部外置（原 `knowledge-service/application.yml` 里是真实 key，`chat-service` / `eval-service` 里是 `sk-placeholder`，
> 后者一旦环境没配就 401 且现象隐蔽）。历史泄露过的 key 建议到厂商后台重置。

**模型接入现状（2026-12）**：chat / eval 都通过 OpenAI 兼容协议调另一台机器的 Ollama（`http://127.0.0.1:11434`），
`CHAT_*` 五项 + 三处超时全部环境变量化，改 `config/secrets.env` 重启即可切换模型，不用重新打包。
embedding 仍走硅基流动 `bge-m3`（内网也有 `bge-m3`，但换它要全量重建 381 片的索引，暂不动）。
代价是内网 7B 在 CPU 上约 2 tok/s：单题 78s（预算 1800）；若追求速度可切 `deepseek-local`（28s，但答案质量明显下降）。
这条线的取舍详见 README 1.1。

---

## 9. 已知限制与演进方向

### 9.1 当前限制

1. ~~**pgvector 未安装**~~：**已解决**——pgvector 0.8.6 已安装，`initialize-schema: true`，354 条向量已重建，检索接口返回真实命中（12/12 冒烟与其明细见 `CODE_REVIEW.md` 第 2 节）。
2. **旧表残留**：`knowledgeService` 库中仍有旧 `kb_*` 表（含历史数据），确认无需迁移后可清理。
3. **无注册中心与配置中心**：服务地址硬编码在网关配置中，扩缩容需改配置重启。
4. **反馈未落库链路**：`chatService_feedback` 表已建但后端未暴露接口，前端仍用 localStorage。
5. ~~**密钥写入源码**~~：**已解决**——两个 key 全部改为 `${ENV_VAR}` 无默认值注入，实际值放在 `config/secrets.env`（已 gitignore）。
   顺带修掉了 `chat-service` / `eval-service` 里的 `sk-placeholder`：那个值会让服务"起得来但每次问答都 401"。
6. **内部 RPC 无鉴权**：`/internal/**` 直接暴露在 8081/8082 上，只靠"网关不转发"来保护。
   单机部署可接受，多机部署需要加 mTLS 或内网 ACL。
7. **旧单体残留**：仓库根仍有 `src/`（旧单体源码）与根 `target/`，不参与构建（父 POM 是 `pom` 打包），
   但会干扰 IDE 索引与代码检索，建议确认无回滚需求后删除。
8. **评测集与语料不匹配**：`dataset.jsonl` 中 19 条 `fact` 题的标准来源是 `示例文档-产品手册.md`，
   而知识库实际只有 3 篇技术文档（RAG 实施方案、面试题知识库、RAG 知识点全景），因此 Recall@5 稳定停在 0.67 左右。
   这是数据缺口，不是链路缺陷；补齐文档后重跑评测才有可比性。
   另：`no_answer` 样本仅 4 条，"无答案正确率 1.00" 这个指标目前没有区分度。
9. **重排在当前语料上是负收益**：实测 C 组（只开重排）Recall 0.62 < A 组基线 0.67，P95 从 2887ms 升到 5720ms；
   混合检索（B）Recall 持平、平均耗时 +29%。所以默认配置保持 `hybrid=false, rerank=false`，
   等语料与查询分布更接近生产后再评估开启。数据见 `CODE_REVIEW.md` 第 2 节。

### 9.2 演进方向

- 召回质量已有基线数据（4 组对比见 `CODE_REVIEW.md`），后续补语料后按同一套评测脚本回归即可。
- 若部署到多机，引入注册中心 / 配置中心，替换静态路由。
- 反馈表接入后端接口，形成"差评 → trace 归因 → 知识缺口"闭环。
- 内部 RPC 加鉴权（内网 ACL / mTLS），网关侧加熔断与重试。
- 评测执行耗时较长，可考虑异步化 + 任务状态查询。
- `chat-service` 当前同时引入 servlet 与 webflux（后者只为 WebClient + SSE 返回类型）；
  若把知识检索改成纯 `RestClient` + `SseEmitter`，可去掉 webflux，少一层依赖与线程模型混用。

---

## 10. 附录：目录结构

```
ai-rag-parent (pom.xml)
├── common                     公共 DTO / 错误契约
├── knowledge-service          入库/索引/检索/分类（原项目主体）
│   └── com.example.airag.knowledgeService
├── chat-service               问答编排/Agent/Prompt/Trace
│   └── com.example.airag.chatService
├── eval-service               评测
├── api-gateway                网关 + 静态页面
├── config/secrets.env         本地密钥（gitignore，由启动脚本加载）
├── sql/
│   ├── knowledge-schema.sql   knowledgeService 建表
│   ├── chat-schema.sql        chatService 建表
│   ├── schema.sql             说明入口（DDL 已拆分，本文件不再执行）
│   └── db-setup.ps1           一键建库/装扩展/建表/验证
├── scripts/
│   ├── db-start.ps1           数据库自检 + 启动（服务/pg_ctl 双路径）+ 就绪体检
│   ├── db-stop.ps1            数据库停止（pg_ctl → 服务 → 进程兜底）
│   ├── start-all.ps1          顺序启动 + 就绪探测 + 载入密钥
│   ├── stop-all.ps1           按 pids.json + 端口兜底停止
│   └── smoke-test.ps1         12 条冒烟用例，退出码可用于 CI
├── CODE_REVIEW.md             代码审查、整改清单与端到端实测记录
├── MICROSERVICES.md           部署速查
└── ARCHITECTURE.md            本文档
```
