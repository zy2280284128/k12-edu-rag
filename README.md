# 青禾智学 · K12 教培 RAG 知识中枢

面向 K12 与升学培训机构的**私有化知识库问答 + 学员服务系统**：六个 Spring Boot 微服务、一套可核验的检索链路、模型跑在你自己的机器上，学员与家长的数据不出内网。

> 演示租户「青禾教育」：少儿编程、科学实验、美术书法、升学提升等课程线的报名、试听、进度、退费口径，全部取自知识库原文，回答里的每条依据都能点回具体文档与段落。

![学员服务中心](docs/学员服务中心-问答与学员卡.png)

---

## 为什么做这个

教培机构的问答不是"通用聊天"能解决的，三个现实约束决定了它必须是一套检索系统：

1. **口径天天变**：课程价格、退费规则、试听政策随招生活动调整。答案必须来自当前版本的文档，而不是模型记忆。
2. **问题高度重复**：报名要什么材料、几岁能报、缺课能不能补、退费几天到账——前 20 个问题覆盖 80% 咨询量，需要秒回且口径统一。
3. **数据不能出校**：学员姓名、手机号、剩余课时属于个人信息，未成年学员更敏感。所以整套系统按"内网部署 + 本地推理"设计，不依赖任何外部 API。

对应到三个设计决定：**检索结果必须可核验**、**固定问题走缓存**、**模型与数据都不出内网**。

---

## 能力地图

| 场景 | 能力 | 入口 |
| --- | --- | --- |
| 学员 / 家长自助 | 7×24 智能应答，范围收敛到「客服语料」分类；回答带引用编号；一键转人工落工单 | `cs.html` |
| 内部教研问答 | 全库问答、多轮会话、流式输出、赞踩反馈、会话历史清空 | `chat.html` |
| 坐席工作台 | 全量工单分页筛选、状态流转（待处理/处理中/已解决/已关闭）、满意度分布、问答质量趋势 | `cs-agent.html` |
| 知识治理 | 分类管理、单文档片段预览、单文件同步入库、BM25 权重在线调整、清空索引 | `knowledge.html` / `ops.html` |
| 评测与运维 | 四组消融评测、答案缓存管理、引用校验调试、运行信息、调用链 | `ops.html` / `index.html` |
| 权限与审计 | 账号/角色/权限点、页面级拦截、接口级拦截、数据范围、操作审计与 CSV 导出 | `admin/*.html` |

---

## 架构

```mermaid
flowchart LR
    U["浏览器"] --> G["api-gateway :8080<br/>JWT / CSRF / 权限点 / 静态页"]
    G --> A["auth-service :8085"]
    G --> K["knowledge-service :8081"]
    G --> C["chat-service :8082"]
    G --> S["customer-service :8084"]
    G --> E["eval-service :8083"]

    C -->|"检索 RPC"| K
    S -->|"问答 RPC"| C
    E -->|"判卷 RPC"| C

    A --> M1[("MySQL<br/>账号 / 角色 / 审计")]
    S --> M2[("MySQL<br/>学员 / 课程 / 订单")]
    K --> P[("PostgreSQL + pgvector")]
    C --> P
    S --> P
    G --> R[("Redis<br/>会话 / token 版本 / 缓存")]
    C --> R
    C --> L["Ollama 本地模型<br/>可换任意 OpenAI 兼容端点"]
    G -.->|"探针上报"| SW["SkyWalking OAP<br/>UI :8088"]
```

六个服务全部只监听回环地址，外部唯一入口是 8080 的网关；直连业务端口会绕过鉴权，所以从网络层就关掉了。

---

## 核心设计

**1. 检索可核验，不是"看起来像"。** 切分按文档结构（标题层级 + 段落）而不是定长滑窗，每个片段保留来源文件名与序号；生成后再跑一遍引用校验，把答案逐句比对回原文，输出 `sentences / supported / hallucinationRate`。核不上的句子会被标出来，而不是照样展示。

**2. 数据范围在检索链路里生效，不是前端藏。** 角色可以只授权某几个知识分类，网关把 `scopes` 注入请求头，knowledge-service 在检索前对候选集求交，交集为空直接拒绝并回明确原因。实测：受限角色只能看到 1 个分类的 5 篇文档，跨范围提问被拒，检索调试也搜不到范围外内容。

**3. 慢机器也能跑。** 纯 CPU 的 7B 模型上，把上下文预算压到 600 字、单片上限 300 字、`max-tokens` 压到 320，换来确定性的响应时间；这些都在配置里可调，不写死在代码里。

**4. 固定问题走缓存，且按索引版本失效。** 缓存 key = `sha256(范围 + 归一化问题)`，附带知识库版本号；文档一更新，旧答案自动作废，不会出现"改了退费规则还是旧口径"。

**5. Agent 两套实现对照。** 手写 ReAct 与原生 function calling 共用同一批工具（`search_kb` / `get_chunk` / `doc_stats` / `list_documents`），可在同一批多跳问题上横向对比，而不是只留一个"看起来更先进"的版本。

**6. 可观测性双轨。** SkyWalking 探针给出跨服务调用链与端点指标；自研 trace 把一次问答拆成 `route / rewrite / retrieve / expand / keyword / filter / assemble / prompt / llm / verify` 十步，逐步耗时落到 PostgreSQL，运维页直接看"这次慢在哪一步"。

---

## 技术栈

| 层 | 选型 |
| --- | --- |
| 语言 / 运行时 | Java 21（虚拟线程）、Maven 多模块 |
| 框架 | Spring Boot 3.5.15、Spring Cloud 2025.0.3（Gateway）、Spring AI 1.0.9 |
| 数据访问 | MyBatis-Plus 3.5.19、Spring Data Redis |
| 存储 | PostgreSQL + pgvector（向量/会话/工单/trace）、MySQL（账号/学务）、Redis（会话/token/缓存） |
| 模型 | Ollama + 任意 OpenAI 兼容端点（默认 deepseek 系；本地可用 7B 量化模型） |
| 可观测 | SkyWalking 10.2 OAP + 9.8 探针、Actuator、自研步骤级 trace |
| 前端 | 原生 HTML/CSS/JS（无构建链）、SSE 流式渲染 |

规模：153 个 Java 源文件、16 个控制器约 90+ 接口、31 条单元测试；演示知识库 10 篇文档 / 461 个片段。

---

## 目录结构

```
MyAiLearn/
├── api-gateway/         # 8080：静态页面托管、路由、JWT 验签、CSRF、权限规则表
├── auth-service/        # 8085：账号、角色、权限点、登录日志、操作审计
├── knowledge-service/   # 8081：切分、入库、向量检索、BM25、混合、重排
├── chat-service/        # 8082：问答编排、SSE、答案缓存、引用校验、反馈、trace
├── customer-service/    # 8084：学员服务、工单、满意度、质量视图
├── eval-service/        # 8083：四组消融评测与报告渲染
├── common/              # 共享 DTO / 异常 / 工具
├── kb/edu/              # 演示语料（5 篇学员服务文档，全部虚构）
├── sql/                 # 各库建表脚本（幂等，可重复执行）
├── scripts/             # 启停、冒烟、CI、SkyWalking、评测辅助脚本
├── docs/                # 架构说明、截图、SkyWalking 接入、开发记录
├── config/              # 配置模板（真实密钥走 secrets.env，已 gitignore）
├── ARCHITECTURE.md      # 分层与关键取舍
├── MICROSERVICES.md     # 服务拆分与接口边界
└── infra/               # 第三方 APM 发行包（约 460 MB，需自行下载，不入库）
```

---

## 快速开始

### 前置

- JDK 21、Maven 3.9+
- PostgreSQL 16+ 且安装 **pgvector**；MySQL 8+；Redis 7+
- 一个 OpenAI 兼容的模型端点：本地 Ollama，或任意云端服务

### 1. 准备配置

新建 `config/secrets.env`（该文件已被 `.gitignore` 忽略，不会入库），按环境填：

```ini
# 数据库
DB_PASSWORD=你的PG密码
AUTH_DB_HOST=127.0.0.1
AUTH_DB_USER=root
AUTH_DB_PASSWORD=你的MySQL密码
AUTH_JWT_SECRET=至少32字节的随机串

# 模型（内网 Ollama 示例；base-url 不要带 /v1，Spring AI 会自己拼）
CHAT_BASE_URL=http://127.0.0.1:11434
CHAT_MODEL=deepseek-7b
CHAT_API_KEY=sk-local
CHAT_MAX_TOKENS=320
CHAT_CTX_BUDGET=600
CHAT_CHUNK_BUDGET=300
```

完整键名看 `config/secrets.env` 的注释；`scripts/start-all.ps1` 会读取该文件并按需注入环境变量（已存在的同名变量优先）。

### 2. 建库

```powershell
# PostgreSQL：三个库，knowledgeService 需要 pgvector
psql -U postgres -c "CREATE DATABASE \"knowledgeService\""
psql -U postgres -c "CREATE DATABASE \"chatService\""
psql -U postgres -c "CREATE DATABASE \"customerService\""
psql -U postgres -d knowledgeService -f sql/knowledge-schema.sql
psql -U postgres -d chatService      -f sql/chat-schema.sql
psql -U postgres -d customerService  -f sql/customer-schema.sql

# MySQL：账号库 + 学务演示库（脚本内含 CREATE DATABASE，幂等）
mysql -u root -p < sql/auth-schema.sql
mysql -u root -p < sql/edu/01-mysql-edu.sql
```

### 3. 构建与启动

```powershell
mvn -B clean package -DskipTests
.\scripts\start-all.ps1
```

启动顺序建议：`auth-service` → `knowledge-service` → `chat-service` → `customer-service` → `eval-service` → `api-gateway`（网关要拉权限缓存，放最后）。脚本默认挂 SkyWalking 探针，找不到探针目录会自动降级为不挂载。

### 4. 导入演示语料

把 `kb/edu/*.md` 通过知识库页面上传，或调 `POST /api/kb/upload`。导入后到「运维台 → 库运维」确认片段数（演示语料为 5 篇 / 41 片）。

### 5. 访问

| 入口 | 地址 | 需要的权限点 |
| --- | --- | --- |
| 控制台首页 | http://localhost:8080/index.html | `menu:console` |
| 学员服务中心 | http://localhost:8080/cs.html | `menu:cs` |
| 坐席工作台 | http://localhost:8080/cs-agent.html | `cs:ticket:handle` |
| 内部问答 | http://localhost:8080/chat.html | `menu:chat` |
| 知识库 | http://localhost:8080/knowledge.html | `menu:kb` |
| 运维台 | http://localhost:8080/ops.html | `menu:eval` |
| 账号 / 角色 / 审计 | http://localhost:8080/admin/*.html | `admin:*` |

首个管理员账号通过 `POST /api/auth/bootstrap` 初始化。**上线前务必修改初始密码、替换 `AUTH_JWT_SECRET`**，并清掉示例账号。

---

## 接口分组

| 前缀 | 说明 |
| --- | --- |
| `/api/auth/**` | 登录/刷新/登出、自助改密、`me`、账号与角色管理、登录日志、操作审计（含 CSV 导出） |
| `/api/chat/**` | 流式问答（SSE：`citations → token* → verify → done`）、会话历史、答案缓存、引用校验、反馈、运行信息 |
| `/api/kb/**` | 分类、文档列表与详情、上传/同步、清空索引、检索调试、运行开关与 BM25 权重 |
| `/api/cs/**` | 学员服务首屏、学员档案、转人工工单、满意度、服务质量、坐席工单流转 |
| `/api/eval/**` | 触发四组消融评测、进度查询、报告列表 |
| `/internal/**` | 服务间同步 RPC（不对外暴露） |

网关的权限规则集中在一张表里（`api-gateway/.../auth/PermRules.java`）：路径前缀 + 方法 → 权限点，顺序敏感，有单测钉住；页面另有独立的页面级权限映射。

---

## 评测

`POST /api/eval/run` 跑四组消融，报告写到 `eval/report-<时间戳>.md|json`：

| 组 | 配置 |
| --- | --- |
| A 向量基线 | 纯向量召回 |
| B 混合检索 | 向量 + BM25 融合 |
| C 重排 | 向量 + rerank |
| D 混合 + 重排 | 全开 |

指标：召回率、答案覆盖率、引用忠实度、幻觉率、平均耗时；数据集 25 题（`eval/dataset.jsonl`）。

**耗时参考**：纯 CPU 的 7B 模型单题约 142 秒，100 次生成需要 3.5～4 小时，适合夜间跑；换 GPU 或云端模型后断言不用改。

---

## 可观测性

- **SkyWalking**：六个服务挂同一套探针，OAP 用 PostgreSQL 存指标，UI 默认 8088（避开网关 8080）。详见 `docs/SkyWalking-接入与使用.md`。
- **自研 trace**：`chatService_traces` 表，一次问答一行，`steps` 为 JSONB，逐步记录相对耗时与输入输出摘要；问答接口在 `done` 事件里回传 trace id，页面卡片可直接对上。

![SkyWalking 服务总览](docs/SkyWalking-服务总览.png)

---

## 已知局限

- 数据范围只做到**分类粒度**，没有文档级、字段级过滤。
- `GET /api/cs/tickets` 按会话 ID 查询，靠 UUID 不可枚举性防护；更严的做法是把工单绑定到登录用户。
- 服务间 RPC 目前靠"只监听回环"兜底，没有内部令牌；跨机部署前必须补。
- 评测集规模小（25 题），适合当回归哨兵，不适合对外宣称效果。
- 演示账号、示例语料、示例手机号均为虚构数据，不含任何真实学员信息。

---

## 路线图

- [ ] 数据范围下沉到文档级与字段级
- [ ] 服务间调用加内部令牌（`X-Internal-Token`）
- [ ] 评测支持增量数据集与历史基线对比曲线
- [ ] 接入 OpenTelemetry 标准链路（当前为 SkyWalking 专有协议）
- [ ] 前端从原生 JS 迁移到组件化框架（当前刻意保持零构建链）

---

## 文档索引

| 文件 | 内容 |
| --- | --- |
| `ARCHITECTURE.md` | 分层、模块边界、关键取舍 |
| `MICROSERVICES.md` | 服务拆分理由与接口约定 |
| `CODE_REVIEW.md` | 自查清单与已修问题 |
| `SMOKE_TEST_REPORT.md` | 冒烟与回归记录 |
| `docs/SkyWalking-接入与使用.md` | APM 接入、端口、启停顺序 |
| `docs/DEVLOG.md` | 从 L1 到 L4 的逐步开发记录（含踩坑过程） |

---

## 许可证

本项目采用 [MIT License](LICENSE)，可自由用于学习、商用与二次开发，保留版权声明即可。

`kb/edu/` 下的示例语料（报名、试听、课程体系、退费发票、账号安全 5 篇）全部为虚构内容，仅用于演示检索效果；替换为自有资料时请自行确认版权与合规。

## 数据合规提示

K12 场景下，学员姓名、手机号、监护人信息、成绩与课时都属于个人信息，部分属于未成年人个人信息。请确保系统部署在受控内网、对外只经网关或 VPN 收敛、日志与 trace 不落敏感字段，并按当地法规完成告知与授权。