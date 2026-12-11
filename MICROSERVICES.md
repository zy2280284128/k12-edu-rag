# ai-rag 微服务架构（2026-12 重构）

原单体项目已重构为 **4 个独立服务 + 1 个公共模块** 的 Maven 多模块工程。原项目的入库/索引/检索能力成为 `knowledge-service`，问答编排、Agent、评测拆为独立服务。

## 1. 服务划分与端口

| 服务 | 端口 | 职责 | 数据归属 |
|---|---|---|---|
| `api-gateway` | 8080 | 静态页面托管 + 路径路由聚合 + CORS | 无状态 |
| `knowledge-service` | 8081 | 文档入库、结构化切分、向量化、混合检索、重排、分类管理、范围解析 | **独占 PostgreSQL**（kb_* 表 + 向量表 + BM25） |
| `chat-service` | 8082 | 问答编排（路由/改写/召回/装配/生成）、ReAct Agent、Function Calling Agent、Prompt、Trace | 无状态，检索走 RPC |
| `eval-service` | 8083 | 四组消融评测、Agent 对照、判卷、报告生成 | 无状态，问答/Agent 走 RPC |

公共模块 `common` 放跨服务 DTO（RetrieveRequest/Response、AskRequest/Response、ScopeRequest/Response、AgentSolveRequest/Response、HitDto、CitationDto）。

## 2. 调用链

```
浏览器 ──> api-gateway:8080
             ├─ /api/kb/**       ──> knowledge-service:8081   (入库/分类/检索调试)
             ├─ /api/chat/**     ──> chat-service:8082        (问答 SSE)
             ├─ /api/agent/**    ──> chat-service:8082        (Agent SSE)
             ├─ /api/prompt/**   ──> chat-service:8082        (Prompt 模板)
             ├─ /api/trace/**    ──> chat-service:8082        (Trace)
             └─ /api/eval/**     ──> eval-service:8083        (评测)

chat-service ──/internal/*──> knowledge-service   (retrieve / keyword / scope / chunks / stats)
eval-service ──/internal/*──> chat-service        (ask / agent/solve / flags)
```

**关键设计**：只有 knowledge-service 读写向量索引与切片表；其它服务绝不碰数据库，全部通过 RPC 取数。避免了"多服务抢写同一份索引"的分布式一致性问题。

## 3. 数据库准备（PostgreSQL 17 + pgvector）

```powershell
# 1. 安装 PostgreSQL 17 + pgvector 扩展（Windows 用预编译 vector.dll）
# 2. 建库
psql -U postgres -c "CREATE DATABASE ai_rag;"
# 3. 建表（向量表由 Spring AI 自动创建 initialize-schema: true）
psql -U postgres -d ai_rag -f D:\workplace\MyAiLearn\sql\schema.sql
```

连接参数（各服务 `application.yml` 环境变量优先）：

- `DB_URL` = `jdbc:postgresql://localhost:5432/ai_rag?sslmode=disable`
- `DB_USER` = `postgres`
- `DB_PASSWORD` = `hsknrr608`

pgvector 安装要点：从 `github.com/andreiramani/pgvector_pgsql_windows/releases` 下载与 PG17 匹配的 `0.8.x_17` 预编译包，把 `vector.control`、`vector--*.sql` 放进 `C:\Program Files\PostgreSQL\17\share\extension\`，`vector.dll` 放进 `C:\Program Files\PostgreSQL\17\lib\`，然后 `CREATE EXTENSION IF NOT EXISTS vector;`。

## 4. 构建与启动

```powershell
cd D:\workplace\MyAiLearn
mvn clean package -DskipTests          # 若 8080 旧服务占用 jar，先停掉：taskkill /PID <pid> /F
.\scripts\start-all.ps1                # 依次起 4 个服务，日志在 logs\<service>.out.log
.\scripts\stop-all.ps1                 # 停止全部
```

> 启动前确认原单体服务（占用 8080）已停止，否则 gateway 端口冲突。

密钥：`DEEPSEEK_API_KEY`、`SILICONFLOW_API_KEY`（知识服务 embedding 用），不设则用 yml 里的占位值（调用模型会失败，但服务能起）。

## 5. 冒烟验证

```powershell
# 网关静态页
curl http://localhost:8080/

# 知识服务：入库统计
curl http://localhost:8080/api/kb/stats

# 问答流式（SSE）
curl -X POST http://localhost:8080/api/chat/stream -H "Content-Type: application/json" `
  -d '{"question":"产品保修期是多久"}'

# 关键词检索调试
curl -X POST http://localhost:8080/api/kb/debug/retrieve?q=保修

# 评测状态
curl http://localhost:8080/api/eval/status
```

## 6. 与原单体的行为一致性

- 检索链路（路由/改写/短查询 BM25 拯救/空召回扩展/RRF 融合/相对过滤/上下文装配）逻辑原样保留，仅检索来源从本地 `HybridRetriever` 改为 `KnowledgeClient` RPC。
- Agent 的 ReAct / Function Calling 两套实现、工具集、Prompt 模板全部保留。
- 评测的四组消融 + Agent 对照 + 三向对照全部保留，执行层改为 RPC 调 chat-service，保证"评测量到的就是线上跑的"。
- 前端静态页面、API 路径完全不变（网关按原路径路由），用户无感。

## 7. 目录结构

```
ai-rag-parent (pom.xml)
├── common                 公共 DTO / 错误契约
├── knowledge-service      入库/索引/检索/分类（原项目主体）
├── chat-service           问答编排/Agent/Prompt/Trace
├── eval-service           评测
├── api-gateway            网关 + 静态页面
└── sql/schema.sql         PostgreSQL 建表脚本
```

## 8. 标准分层架构（Controller → Service 接口 → ServiceImpl → Mapper → DB）

所有服务统一按标准三层/四层结构组织，依赖接口不依赖实现：

| 层 | 命名规范 | 说明 |
|---|---|---|
| Controller | `XxxController` | 只依赖 Service 接口，构造器注入 |
| Service 接口 | `XxxService` / `XxxStore` | 定义业务契约与内部 record DTO |
| Service 实现 | `XxxServiceImpl` / `XxxStoreImpl` | `@Service` / `@Repository`，实现接口 |
| Mapper | `XxxMapper extends BaseMapper<Entity>` | MyBatis-Plus，复杂 SQL 用注解 |
| 实体 | `XxxEntity`（entity 包） | Lombok + `@TableName` |

**数据库访问：MyBatis-Plus（已移除全部 JdbcTemplate）**
- 父 POM 统一管理 `mybatis-plus-spring-boot3-starter:3.5.19`，`common` 之外各服务按需引入。
- knowledge-service：`KbChunkMapper` / `KbSourceMapper` / `KbCategoryMapper` / `KbDocCategoryMapper`。
- chat-service：`ChatMessageMapper` / `ChatTraceMapper` / `ChatFeedbackMapper`。
- 配置：`map-underscore-to-camel-case: true`，mapper XML 位置 `classpath*:/mapper/**/*.xml`（当前 SQL 全用注解，XML 目录预留）。

**Service 接口化清单（共 9 组，接口名保持不变，调用方零改动）**
- knowledge：`IngestService` / `IngestTaskService` / `RerankService` / `IndexStore` / `KbCategoryStore`
- chat：`RagChatService` / `ConversationStore` / `TraceWriter`
- eval：`EvalService`

**chat 数据落库（相对原内存版的行为变化）**
- `ConversationStore` 由内存 `ConcurrentHashMap` 改为 `chatService_messages` 表，重启不再丢会话；仍按"轮"淘汰，只保留最近 6 轮（12 条）。
- `TraceWriter` 由 JSONL 文件 + 内存 deque 改为 `chatService_traces` 表；`recent()` 从库里倒序取，输出结构与原 `toMap()` 完全一致，前端 `/api/trace/recent` 无感。
- `chatService_feedback` 表与 `ChatFeedbackMapper` 已建（备用），前端反馈当前仍用 localStorage，后端未暴露接口。
- `schema.sql` 为 `chatService_traces` 增加了 `total_ms` 列，并用 `ALTER TABLE ... ADD COLUMN IF NOT EXISTS` 兼容已建库。

**数据源配置**
- knowledge-service 与 chat-service 均通过 `DB_URL` / `DB_USER` / `DB_PASSWORD` 环境变量注入（配置文件只放占位符，无明文密码），JDBC 带 `sslmode=disable` 规避本地 SSL 协商问题。
- 两个服务共用同一个 `ai_rag` 库，但各自只读写自己数据域的表。
