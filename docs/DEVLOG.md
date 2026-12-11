# 开发记录（原 README，2026-12 归档）

> 这份文档是项目从 L1 到 L4 的逐步开发记录，含当时的配置与踩坑细节。README.md 是面向访客的项目介绍，这里是过程资料。内网地址已统一替换为示例地址。

# ai-rag · 本地知识库问答（L1 + L2 + L3）

JDK 21 + Spring Boot 3.5.15 + Spring AI 1.0.9 的本地 RAG 项目：文档入库 → 结构化切分 → 向量化 → 混合检索/重排 → 流式问答 → 自动评测。

**入库与问答是两个独立页面，互不越界**；能力分三层：L1 数据管道、L2 检索质量、L3 评测体系。

## 1. 启动

五个微服务 + PostgreSQL，用 `scripts\serve.ps1` 一条命令管起来：

```powershell
cd D:\workplace\MyAiLearn
.\scripts\serve.ps1 up         # 按序起：knowledge(8081) -> chat(8082) -> customer(8084) -> eval(8083) -> gateway(8080)
.\scripts\serve.ps1 status     # 五个服务 + 数据库：端口 / PID / 健康 / jar 构建时间
.\scripts\serve.ps1 down       # 逆序停，并校验 8080-8083 全部释放
.\scripts\serve.ps1 restart    # 先停再起
.\scripts\serve.ps1 logs -Service chat-service   # 看某个服务的输出
```

双击版：`scripts\start.bat` / `scripts\stop.bat`（找不到 pwsh 时自动回退到系统自带 5.1）。

打开 `http://localhost:8080/`。密钥放 `config/secrets.env`（`DB_PASSWORD` / `DEEPSEEK_API_KEY` / `SILICONFLOW_API_KEY` / `CHAT_*`），脚本启动时注入成环境变量，已存在的同名环境变量优先。问答模型现在走内网 Ollama，见 1.1；`DEEPSEEK_API_KEY` 暂时是失效的，留着只为切回云端时不用改脚本。

首次构建：`mvn clean package -DskipTests`。

knowledge-service 启动时从 `D:/edu-rag-data/data` 加载索引快照，**不重新调 embedding**（文档有变动时才增量补）。

为什么顺序不能乱：knowledge 被 chat 依赖、chat 被 gateway 兜着，被依赖的先起；停的时候反过来先摘网关，否则停止过程中每个请求都是 502。

两个容易踩的点：
- `up` 发现端口已在监听会**直接拒绝**（半启动状态最难查），要么 `restart`，要么 `up -Only <服务名>` 补一个。
- 从 IntelliJ Run/Debug 起的服务也会被 `down` 停掉（它同样占着端口），想保留调试会话用 `down -KeepIde`。

## 1.1 模型接入：内网 Ollama，不走收费 API（2026-12 起）

官方 `api.deepseek.com` 的 key 已 401（欠费/失效），问答侧改成调另一台机器上的 Ollama（`http://192.168.0.10:11434`，OpenAI 兼容接口，不校验密钥）。配置全部走环境变量，`application.yml` 只留云端默认值，所以同一份 jar 既能连内网也能连云端。

```text
CHAT_BASE_URL   http://192.168.0.10:11434     # 不带 /v1，Spring AI 自己拼 /v1/chat/completions
CHAT_API_KEY    sk-local                      # Ollama 不校验，但 Spring AI 要求非空
CHAT_MODEL      deepseek-7b                   # 可用：deepseek-7b / deepseek-local(1.8B) / qwen3:4b
CHAT_MAX_TOKENS 600                           # 答案就那么几句，2048 是白等；给小于 1024 时 R1 会吐思考过程吃光正文
CHAT_CTX_BUDGET 600                           # 喂给模型的上下文字符预算：3000→1800→600
CHAT_CHUNK_BUDGET 300                         # 单片上限：预算 600，两片各取 300 字
CHAT_MIN_SIMILARITY 0.60                      # 向量相似度低于它（且 BM25 也没命中）＝知识库里没有 → 直接拒答
CHAT_MIN_BM25 6.0                             # BM25 豁免线：字面命中够强就放行，救"发票怎么开"这类低分口语问法
CHAT_EXPAND_ENABLED false                     # 召回为空时换说法再查，本地小模型一跳几十秒，关掉
CHAT_CACHE_ENABLED true                       # 客服固定问题答案缓存
CHAT_RPC_TIMEOUT 240                          # /internal/ask 同步等待上限（秒）
EVAL_RPC_TIMEOUT 300                          # eval 调 chat 的等待上限，须大于上面那个
CHAT_AGENT_STEP_TIMEOUT 120                   # ReAct 单步 LLM 超时
```

换模型只改 `config/secrets.env` 的 `CHAT_MODEL` 再重启 chat-service（脚本会自动重载 secrets），不用改代码、不用重新打包。

本机实测（同一套 RAG 提示 + 5 片上下文，问题都是"宽带报障多久能上门"）：

| 模型 | 端到端 | 答案质量 |
| --- | --- | --- |
| `deepseek-7b` | 78s（预算 1800）/ 127s（预算 600，机器实测 prefill 仅 10 tok/s） | 正确，带 `[1][2]` 引用，verify 幻觉率 0 |
| `qwen3:4b` | 直连 90s | 正确 |
| `deepseek-local`（1.8B） | 28s | 崩坏（"区区 24 小时内上门"，12 token）——快但不会跟格式 |

结论：默认用 `deepseek-7b`，慢但能答对；要演示流畅度再临时切 `deepseek-local`，接受答案质量损失。

超时这条线是踩出来的：内部 RPC 原来写死 120s（按云端秒级响应定的），换 7B 后单题 130s，判卷直接整批 `DEPENDENCY_UNAVAILABLE`，所以把三处超时和上下文预算全改成了配置。

### 1.1.1 慢机器上的三件配套改造（2026-12-09）

模型一慢，整条链路的设计前提就变了。三处改动都是为了"不让用户在慢模型上干等"：

1. **上下文压到 400~600 字**：`CHAT_CTX_BUDGET=600` + `CHAT_CHUNK_BUDGET=300`。光有总预算不够——一片 800 字的原文会吃掉全部额度，剩下全被丢或被截成半句，所以要按片先切一刀，变成"两片各取最相关的一段"。
2. **库外问题不硬答**：检索分低于 `CHAT_MIN_SIMILARITY` 且 BM25 也没命中，就判定"知识库里没有"，**不调模型**直接回拒答话术，`verify.refusal=1`，客服页据此挂转人工卡片。实测 **1.1 秒**返回（原来要等模型编 30~130s）。阈值是拿 13 条真实问题标定的：库内最低 0.551（发票怎么开，靠 BM25 7.86 豁免）、库外最高 0.538（股票代码），所以取 0.60 + BM25 6.0 双条件。
3. **固定问题走缓存**：客服首屏 8 条快捷问题的答案在同一版语料下是稳定的，存 `chatService_answer_cache`，命中**毫秒级**。key = sha256(文档范围 + 归一化问题)，并用 `knowledge /internal/version`（源文件 hash 摘要）做失效依据——**文档一改，缓存自动不命中**，不会出现"语料更新了答案还是旧的"。

4. **路由短路**：缓存查在路由之前，且范围收敛时 Router 只走规则、不调模型。起因是"流量用超了会被限速吗"这 10 个字没命中疑问词规则，路由去调了一次 7B，**70 秒**——而缓存本身 22ms 就命中了。修完 8 条固定问题 0.04~0.51s。

```powershell
.\scripts\warm-cs-cache.ps1 -Wait -Clear   # 清空并预热 8 条，前台等它跑完（8 条约 10 分钟）
GET  /api/chat/cache/stats                  # 看条目数与命中次数
```

## 1.2 目录布局（2026-12 起：代码仓与资料分离）

代码仓只放代码，所有"资料型"目录搬到了 `D:\edu-rag-data`，通过环境变量 `KB_HOME` 覆盖（默认值已写进 `application.yml`）：

```text
D:\workplace\MyAiLearn        代码仓：README / src / scripts / logs / pom.xml / target
D:\edu-rag-data
├─ docs        原始文档（上传落盘 + 启动时按目录增量入库）
├─ data        运行期数据：chunks.jsonl / manifest.json / vector-store.json / kb-categories.json / trace/
├─ eval        评测数据集 + report-*.md
├─ prompts     9 个外置模板（改完 POST /api/prompt/reload）
└─ 交付文档    方案、复盘、面试材料（7 份，保持 README 之外的"过程文档"）
```

为什么这么分：`data` 是"索引"（可重建），`docs` 是"事实来源"（要备份），`eval` / `prompts` 是迭代资产；把它们和代码混在一个仓里，换机器、做备份、给面试演示时都要连代码一起拷贝，而且 `git status` 永远脏。
改路径只改一处：`app.rag.docs-dir|data-dir|eval-dir|prompt-dir`，或设 `KB_HOME=D:/data/kb` 整体搬家。

## 2. 页面

| 路径 | 职责 | 不含什么 |
|---|---|---|
| `/index.html` | 工作台：4 个指标卡 + **三个入口卡（三张卡直接进三个页面）** + 文档表 + 运行信息 + 最近评测 | 无上传、无提问 |
| `/chat.html` | 问答工作台：**左会话栏（新建/历史/知识库范围：按分类 + 按文档）** + 中间流式对话（引用、可信度、赞踩） + 右运行信息 | **无任何 file input** |
| `/knowledge.html` | 知识管理：知识库分类（新建/改名/删分类/筛选）+ 知识库管理（上传可选归入哪类 / 文档表可改归属 / 行勾选后**彻底删除**：删源文件+索引+归属，二次确认弹窗）+ 权限与审计 | **无提问框** |
| `/upload.html` | 文档入库：拖拽/选择 → 异步上传 → 轮询进度 → 文档表格（可删）。知识管理页的上传区块与它共用 `upload.js` | **无提问框** |
| `/ops.html` | 运营与评测：命中率分析 / 效果评测 / 差评归因 / 版本与更新 / 知识补全 | 无上传、无提问 |

静态资源按类型分目录、按页面分文件，每个页面只加载自己需要的那几个：

```
src/main/resources/static/
├── index.html  chat.html  knowledge.html  upload.html  ops.html
├── css/  common.css（设计变量 + 控制台外壳：侧栏/顶栏/页头/面板/表格/标签/按钮/机器人/入口卡/页内锚点）
│         chat.css（三栏会话布局/消息行/引用清单/反馈/思考面板/输入区/右侧信息栏）
│         knowledge.css（指标卡三列 + 上传区压矮 + 审计表贴合）
│         upload.css（拖拽区/动作行/进度条）
│         ops.css（命中率三列/评测表/流水表/版本卡）
└── js/   common.js（机器人组件/页头插画/侧栏统计/文档表格 window.App）
          chat.js（会话与范围 + SSE 解析 + 流式渲染 + 引用 + 反馈 + Agent 思考面板）
          knowledge.js（页内锚点高亮 + 指标卡 + 审计流水）
          upload.js（提交任务 + 轮询进度 + 列表刷新）
          ops.js（检索对照/评测轮询/反馈与流水/模板版本）
```

### 三个入口 = 三个页面 = 三条权限边界

首页不再是"三列能力清单"，而是**三张卡直通三个独立页面**。这样做的理由只有一个：后面接账号体系时，靠 URL 就能做权限，不用再拆页面。

| 入口卡 | 角色 | 落到哪个页面 | 里面有什么 |
|---|---|---|---|
| 问答工作台 | 使用者 | `/chat.html` | 会话与历史 / 提问与知识库范围 / 流式回答与引用 / 可信度自查与赞踩 |
| 知识管理 | 维护者 | `/knowledge.html`（`#kb` 上传与文档表，`#audit` 权限与审计） | 上传解析 / 切片索引 / 删除重建 / 能力边界 + 操作留痕 |
| 运营与评测 | 运营 / 评测 | `/ops.html`（`#hit`/`#eval`/`#trace`/`#version`/`#fill`） | 命中率三列对照 / 四组消融 / 差评归因 / 模板版本 / 知识补全 |

接权限时的最小改法：`/chat.html` 给 `ROLE_USER`，`/knowledge.html` 给 `ROLE_MAINTAINER`，`/ops.html` 给 `ROLE_OPS`；首页三张卡上已经写了 `data-role`，登录后按角色 `querySelectorAll('.module[data-role]')` 过滤即可。**当前项目没有登录体系**，顶栏 `admin` 是静态标识，`knowledge.html#audit` 里逐条写了"哪些是真做了、哪些还只是预留"。

权限与审计为什么放在知识管理页而不是单独一页：改库的人和查改动记录的人通常是同一个角色，先按角色合并，等真有多角色再拆，比一开始摆两个空壳更实在。

会话栏的三层数据分工要说清楚，否则很容易做错：

- **服务端 `ConversationStore`** 只保留 6 轮上下文（给改写器消解指代用），重启即清；
- **`localStorage.rag.sessions.v1`** 存"这台浏览器聊过哪些会话"（标题 + 时间），关掉再开还在；
- **`sessionStorage.rag.cid`** 存当前会话 id，新标签页是一轮干净对话。

历史回放只能复原正文——引用片段和耗时都不落库，所以回放时会显式标注"仅正文"，而不是假装引用还在。

知识库范围（`sources` / `categoryId`）是**检索前置硬过滤**，不是权限：它能把"串库答偏"按住，但知道接口就能绕过，`knowledge.html#audit` 里如实写了这一条。

范围分两级、互斥：**按分类**（`categoryId`）和**按文档**（`sources` 数组）。前端选分类就发 `categoryId`，选到具体文档就发 `sources`，都不选=全库。

为什么"解析范围"放在服务端（`service/kb/KbScopeResolver`）而不是前端把分类拆成文档名：

1. 空范围必须有明确语义。前端把空数组传上来，后端一律当"全库"——一旦某个分类刚被清空，用户以为只查这一类，实际却在全库检索，这种静默放大只能由服务端拦住（直接报"分类下还没有已入库文档"）。
2. Agent 模式下工具是唯一取数通道，范围要能传到工具里（`ToolContext.scope` / `FcTools.scope`）。`search_kb`、`list_documents`、`doc_stats`、`get_chunk` 全部认这个范围，`get_chunk` 还会拒绝范围外的 chunkId——否则模型可以绕开范围直读正文。
3. 以后做权限分离时，范围应该是"服务端裁定的可见集"，客户端只能申请、不能决定。

### 知识库分类：是标签，不是目录树

一篇文档只属于一个分类（并集），所以界面用"分类卡 + 下拉"，没有做可无限嵌套的树——树会让人以为能套三层，实际检索时又解释不清"子分类要不要一起召回"。

三个设计决定，都是为了不把管理功能做成索引的负担：

- **分类不写进切片元数据**，单独存 `data/kb-categories.json`（分类列表 + 文档→分类的映射）。改分类只改这一份小文件，**不触发重新向量化**；删索引也不会误删分类。
- **删非空分类默认拒绝**（400），要么先把文档移走，要么明确勾"一并转为未分类"。静默清空归属最容易让人以为文档丢了。
- **上传时先记归属再解析**：解析要几十秒，这期间表格里就能看到它落在哪个分类，而不是等任务成功后才知道归错地方。

分类已经用在两个地方：管理视图（分组、筛选、计数）和问答范围（`categoryId` 前置过滤）。接权限时它就是现成的抓手——"这个角色只看规章制度分类"，等于把 `categoryId` 从"用户可选"改成"服务端按角色注入"，检索链路一行都不用改。

### 视觉层：企业控制台的骨架 + 一只吉祥物

页面不再是居中卡片式的 demo，而是三件套：**深蓝固定侧栏 → 白色顶栏（面包屑 + 用户）→ 浅灰内容区（带天际线横幅的页头 + 白面板 + 数据表格）**。

- 一套蓝走到底：主色 `#1664FF`、侧栏深蓝 `#07223D → #0A2946`，状态色只用于标签（绿/蓝/橙/红浅底深字），不做彩色渐变按钮。
- 圆角收到 4/8px、阴影只留 1px，密度按后台来（正文 13.5px、表格行 12px 内边距 12px）——这是"像企业系统"和"像作品集"最直接的区别。
- 机器人仍是内联 SVG（`common.js` 的 `App.robot(size, state)`），只在四处出现：侧栏 logo 26px、空状态 84px、上传拖拽区 52px、消息头像 32px。三态由 CSS 驱动（`idle` 眨眼 / `thinking` 眯眼+天线呼吸 / `answer` 轻跳）。
- 页头天际线是**代码画的 SVG**（`App.ART.skyline`，`data-art="skyline"` 挂载），不引外部图片，离线可用。
- 表格统一由 `App.renderDocTable(tbody, documents, opts)` 渲染，三页共用一份列定义；窄屏自动隐藏"类型/占比"两列，避免文件名被压成竖排。
- 全部动画在 `prefers-reduced-motion: reduce` 下停止。
- 静态资源版本号统一 `?v=13`，改完样式记得同步推版本，否则浏览器缓存会让你以为没生效。

### Prompt 资产：`D:/edu-rag-data/prompts`（L4-M0 起）

prompt 不再是 Java 常量，而是磁盘上的 md 文件：

```
prompts/
├── answer.system.zh.v1.md    system：约束与规则（保留，可切回做 A/B）
├── answer.system.zh.v2.md    system：首句给结论、禁 markdown、反注入（默认）
├── answer.user.zh.v1.md      user：{{context}} + {{question}}
├── router.zh.v1.md           意图分类（输出 JSON）
├── rewrite.zh.v1.md          多轮指代改写（M2）
├── expand.zh.v1.md           召回为空时的查询扩展（M2）
├── judge.zh.v1.md            忠实度校验（M2）
├── react.zh.v1.md            Agent 的 ReAct 协议与工具清单（M3）
└── fc.zh.v1.md               原生 function calling 的系统提示（A6）
```

启动时会把 jar 内的出厂模板补齐到 `D:/edu-rag-data/prompts`（已存在的不覆盖），之后一律读磁盘。改完执行 `POST /api/prompt/reload` 立即生效，不用重新打包。

占位符用 `{{name}}` 而不是 `{name}`——Spring AI 的 `PromptTemplate` 自己占 `{}`，混用会导致渲染失败。渲染后若仍残留 `{{`，说明变量没传全，会直接抛错而不是把半成品 prompt 发给模型。

## 3. 运行期数据（三份，不进版本库）

```
data/
├── chunks.jsonl       片的正文与来源 —— 事实来源
├── manifest.json      每个文件的 hash / 片数 / chunk id 列表 —— 判断增量的依据
├── vector-store.json  向量快照 —— SimpleVectorStore.save 的产物，纯索引
└── trace/yyyyMMdd.jsonl  每次提问的逐步耗时（L4-M0 新增，可随时删）
```

`SimpleVectorStore` 只能 add/delete/search/save/load，**无法列出全部片**，所以"片"的事实来源必须是 `chunks.jsonl`，向量库只是可重建的索引。三份文件必须同进同退（chunk id 对不上就会召回不存在的片），写入走 `.tmp` + `ATOMIC_MOVE` 原子替换。

删掉整个 `data/` 等于清空索引，下次启动按 `docs/` 全量重建（会调 embedding）。

## 4. 接口

| 方法 | 路径 | 说明 |
|---|---|---|
| POST | `/api/kb/upload` | form-data `file` + 可选 `categoryId`；**异步**，立即返回 `{taskId, fileName, categoryId}` |
| POST | `/api/kb/upload-sync` | 同步入库，给脚本用；返回 `{chunks, changed, totalInStore}` |
| GET | `/api/kb/tasks/{id}` | 任务状态 `RUNNING / SUCCESS / SKIPPED / FAILED` |
| GET | `/api/kb/stats` | `{totalChunks, documents: {文件名: 片数}}` |
| GET | `/api/kb/documents` | `{文件名: 片数}` |
| GET | `/api/kb/categories` | `{categories:[{id,name,docs[],docCount,chunkCount}], uncategorized, totalDocs, totalChunks}` |
| POST | `/api/kb/categories` | body `{name}`，新建分类；重名/非法字符返回 400 |
| PATCH | `/api/kb/categories/{id}` | body `{name}`，重命名 |
| DELETE | `/api/kb/categories/{id}?moveDocs=` | 删分类；`moveDocs=false` 时非空分类拒删（400），`true` 则文档转未分类 |
| POST | `/api/kb/categories/assign` | body `{name, categoryId}`，改文档归属（`uncategorized` 或空 = 移出分类） |
| DELETE | `/api/kb/documents/{name}?deleteFile=` | 下线一篇文档（可连源文件一起删），同时清掉分类归属 |
| POST | `/api/kb/clear` | 清空索引 |
| POST | `/api/chat/stream` | **SSE**：`citations → token×N → done`，异常发 `error`；body 可带 `sources`（文档名数组）或 `categoryId`（分类）限定检索范围，二者互斥；`conversationId` 开启多轮记忆 |
| POST | `/api/chat/citations` | 只返回检索结果（不生成），调试检索用 |
| GET/DELETE | `/api/chat/history?conversationId=` | 查看/清空某个会话记住的消息（验证会话记忆） |
| POST | `/api/chat/faithfulness` | 忠实度校验：body `{answer, citations:[{source,text}]}`，返回 `{faithful, unsupported[], comment}` |
| POST | `/api/kb/bm25-weight?w=` | 运行期调 BM25 权重，`scripts/bm25-sweep.js` 用它做网格搜索 |
| GET | `/api/prompt/list` | 列出所有 prompt 模板：key / 版本 / 字数 / 首行 |
| POST | `/api/prompt/reload` | 改完 `D:/edu-rag-data/prompts/*.md` 后热加载，无需重启 |
| GET | `/api/trace/recent?limit=` | 最近 N 次提问的逐步耗时（retrieve / rerank / filter / prompt / llm） |
| GET | `/api/kb/debug/retrieve?q=&sources=` | **三段召回**：vector / bm25 / fused，各带 preview |
| GET/POST | `/api/kb/flags?hybrid=&rerank=` | 运行期开关，消融实验用 |
| POST | `/api/eval/run` | 异步跑四组消融评测 |
| GET | `/api/eval/status` | 评测进度与四组指标 |
| POST | `/api/agent/stream` | **Agent SSE**：`step → observe → step → … → citations → token×N → done`，body `{question, conversationId, sources?, categoryId?}`；范围会传进工具的 `ToolContext`，`search_kb` / `list_documents` / `doc_stats` 都只在该范围内取数 |
| GET | `/api/agent/tools` | 列出 Agent 注册的工具及其 description / 入参示例 |
| POST | `/api/eval/agent` | 异步跑「固定链路 vs Agent」对照（多跳题集） |
| GET | `/api/eval/agent/status` | 对照实验进度与报告路径 |
| POST | `/api/agent/fc/stream` | 原生 function calling 版 SSE：`tool → citations → token → done`（无 `step`，框架内部执行工具） |
| POST | `/api/eval/fc` | 异步跑「固定链路 / 手写 ReAct / 原生 FC」三向对照 |
| GET | `/api/eval/fc/status` | 三向对照进度与报告路径 |

## 5. 检索流水线（L2 + L4-M2）

```
问题
 ├─ 归一化（去多余空白）
 ├─ 路由（M1）──── 寒暄/元问题 → 固定话术直接回，不做检索（实测 3.2s → 0.2s）
 │                ├ 含疑问特征 → 判定为知识问题，跳过模型分类
 │                └ 短而模糊 → 调一次 LLM 分类（结构化输出，失败按"需要检索"兜底）
 ├─ 查询改写（M2）── 有历史 + 有指代（"那电池呢"）→ 改写成独立问句
 │                  └ 无历史 / 无指代 → 跳过，省一次模型调用
 ├─ 召回 candidateK=20 ── ① 向量检索（bge-m3，SimpleVectorStore，similarity=1-distance）
 │                      └ ② BM25（手写 Okapi，k1=1.5 b=0.75；中文 bigram，英文整词）
 ├─ 短查询拯救（M2）── ≤6 字且向量分 <0.55 → 补一路 BM25 再 RRF 融合（纯 CPU，约 15ms）
 ├─ 扩展（M2）──── 召回彻底为空 → LLM 生成 3 种说法各查一遍，RRF 合并
 ├─ 融合 RRF：score = Σ weight/(60+rank)，向量 1.0 / BM25 0.1
 ├─ 重排：bge-reranker-v2-m3 对 20 个候选精排取 top 5
 ├─ 过滤：未开重排时做"相对 85%"过滤；开了重排不再叠（relevance 分与相似度不同量级）
 ├─ 装配（M2）──── 同文档相邻片拼回（去重叠）、文本相似 >0.85 去重、按 3000 字预算裁剪
 ├─ 生成：DeepSeek 流式，引用里带相关度
 └─ 校验（M2，按需）── 点"查可信度"才跑：逐句判断是否有引用支撑，给 0~1 分
```

BM25 权重默认 **0.05**，来自 `scripts/bm25-sweep.js` 的网格搜索（21 条题：0 和 0.05 都是 21/21 命中第一，≥0.1 掉到 20/21）。这个数字以前是拍的，现在有数据。

装配这一步是纯 CPU（几毫秒），不改模型也不加延迟，但能减少"两段重复内容"和"答案被切成两半"这两类问题。实测在本语料上效果有限（相对过滤已经把上下文压到 1~3 片），多片场景下出现过 5 片并成 3 块。

`GET /api/trace/recent` 能看到每一步的耗时与输入输出，调参时先看它。

### Agent 链路（L4-M3，页面上开关控制）

打开「深度检索 Agent」后，请求走 `/api/agent/stream`，主链路换成手写 ReAct 循环：

```
问题
 └─ 最多 5 步，每步输出一个 JSON：
      {"thought":"…","action":"search_kb","actionInput":{"query":"…"}}
      {"thought":"够了","action":"final","answer":"…"}
    ├─ 工具白名单：search_kb / get_chunk / list_documents / doc_stats
    ├─ 工具结果回填为 observation（模型侧 900 字、界面侧 320 字）
    ├─ 单步超时：LLM 30s、工具 15s
    └─ 收口：解析失败 → 原文当答案；5 步用完 → 强制 final
```

- 引用编号由 `ToolContext` 全请求递增分配，同一片段重复命中复用编号，所以答案里的 `[n]` 一定能对上引用列表。
- 前端把 `step`/`observe` 渲染成气泡顶部的「思考过程」面板，执行中展开、结束折叠。
- **默认关**：实测 Agent 平均 7.5s / 3.7 步，固定链路 3.2s；对普通问题并不更准（多跳题两边都 10/10，指标饱和）。
- 它真正的增量是**工具型问题**：问"知识库里收录了哪些文档"，固定链路会把正文里提到的文件名当成已入库文档（凭空多两个），Agent 直接读索引元数据答"3 个文档 / 219+25+6 片"。

对照数据见 `D:/edu-rag-data/eval/report-agent-20261207-2110.md`。

### A6：原生 function calling 版（同一批工具，另一套循环）

`agent/fc/` 下另写一版：`FcTools`（`@Tool` 注解，每个请求 new 一个实例，工具内部记账）+ `FunctionCallingAgent`（一行 `.tools(tools)` 把循环交给框架）。

差别只有一处但很关键——**循环由谁驱动**：

| | 手写 ReAct | 原生 FC |
|---|---|---|
| 循环位置 | Java 里，每步可打断 | 框架内部，拿不到中间思考 |
| 步数控制 | 代码硬控 5 步 | 框架不喊停，只能在工具层第 6 次调用时拒绝 |
| 输出解析 | 要自己剥 JSON、失败要兜底 | 框架处理，没有解析失败这回事 |
| 前端可展示 | `step`/`observe` → 思考过程面板 | 只能展示"调了哪些工具" |
| 代码量 | 多约 200 行 | 少一半 |

`POST /api/eval/fc` 会把三组跑在同一套多跳题上，报告见 `D:/edu-rag-data/eval/report-fc-*.md`。

关键参数（`application.yml` → `app.rag`）：

```yaml
chunk-size: 800        chunk-overlap: 350     splitter: structure   # structure | token
top-k: 5               candidate-k: 20        similarity-threshold: 0.45
hybrid-enabled: false  rerank-enabled: false  rerank-top-n: 5
rerank-model: BAAI/bge-reranker-v2-m3
```

两个开关默认关闭，是为了让"基线"永远可复现；线上按评测结论再打开。

### 为什么是结构化切分

固定 800 token 会把多个问答切进同一片：原切分下"Sentinel 滑动窗口为何默认 2 个 500ms 窗口"这一问，top1 是一片讲 Nacos 的混合片（similarity 0.683）。改成按行首 `#{1,6}` 标题或"编号 + 问号结尾"的问题切，超长段再按句子窗口（带 overlap）切之后：

- 同一问题 top1 变成精确的 Q&A 片，**similarity 0.816**，BM25 分 61.7
- 语料从 73 片变成 **225 片**（手册 6 + PDF 219，约一题一片）
- 代价：换切分必须清空 `data/` 全量重建

## 6. 评测体系（L3）

评测集 `D:/edu-rag-data/eval/dataset.jsonl`，25 条：手册 7（事实/归纳/跨段落）+ 2 条无答案 + PDF 14 + 2 条无答案。PDF 那 14 条**故意不抄标题**，全部改写成用户口吻的转述（"限流统计的窗口粒度是怎么划分的？"），否则问题原文就在索引里，Recall 恒为 1，等于没测。

四个指标，定义写清楚才能读：

| 指标 | 定义 | 怎么看 |
|---|---|---|
| Recall@5 | 召回的 5 片里**是否有一片包含标准答案**（片内关键事实匹配，逐片判） | 低 → 切分/召回/融合的问题 |
| 答案正确率 | 让 LLM 判卷：回答是否覆盖参考答案的关键信息（允许同义改写与补充） | 低 → 生成或上下文不足 |
| 忠实度 | 回答是否只依据召回片段（LLM 判卷，异常算 0） | 低 → 在自由发挥，收紧 prompt / 降温度 |
| 无答案正确率 | no_answer 题是否老实说"未找到" | 低 → 幻觉，最伤体验的指标 |

跑法：

```powershell
(Invoke-RestMethod -Uri "http://localhost:8080/api/eval/run" -Method Post)
(Invoke-RestMethod "http://localhost:8080/api/eval/status").reports | Format-Table variant,recall,correct,faithful,noAnswer,p95,avgMs
```

25 题 × 4 组 ≈ 100 次问答，约 4 分钟；报告自动写到 `D:/edu-rag-data/eval/report-yyyyMMdd-HHmm.md`。

### 最新结果（`D:/edu-rag-data/eval/report-20261208-0919.md`，M4 收口回归）

| 组 | 混合检索 | 重排 | Recall@5 | 答案正确率 | 忠实度 | 无答案正确率 | P95 | 平均耗时 |
|---|---|---|---|---|---|---|---|---|
| A 向量基线 | 关 | 关 | 1.00 | 1.00 | 1.00 | 1.00 | 3557ms | 2256ms |
| B 混合检索 | 开 | 关 | 1.00 | 1.00 | 1.00 | 1.00 | 9350ms | 2870ms |
| C 重排 | 关 | 开 | 1.00 | 1.00 | 1.00 | 1.00 | 2117ms | 1452ms |
| D 混合+重排 | 开 | 开 | 1.00 | 1.00 | 1.00 | 1.00 | 1755ms | 1285ms |

四组全满分、零 bad case——这次连 B 组也不再掉点，原因是 M2 把 `bm25Weight` 从 0.1 压到 **0.05**（网格搜索得出），BM25 只做微调、不再把语义正确的片挤走。对照历史报告 `report-20261202-1113.md`（B 组 0.90）：**同一套题、同一个系统，唯一的改动是一个权重**，这是本项目最干净的一次「参数影响结论」的证据。

读这份表要有两条克制：

- **准确率已经到天花板，没有区分度。** 25 题全对说明这套 250 片语料测不出四组差异，再往上加模块也不会让正确率变化。能看的只剩**成本项**：D 组平均 1285ms，比 A 组 2256ms 快 43%（重排把上下文改短了，生成更快），但同轮 B 组 P95 冲到 9350ms——单次延迟受模型服务波动支配，均值也不稳，**不要拿这份表给重排背书"又快又准"**。
- **判断一个模块该不该开，靠的是 bad case 归因，不是总分。** 总分饱和时，A9 那类"B 组精确挤掉正确片"的个例才是决策依据。

历史记录见 `report-20261207-1938.md`（M2 全链路）、`report-20261207-1919.md`（M1）。

条件结论（承接上一份报告）：

- A/C/D 早已打到天花板，再加模块只能在延迟上体现成本。
- 早期 B 单独开混合会掉点，因为 BM25 在这套语料是**弱召回者**：中文 bigram 命中多但语义常不对，融合会让"字面最像"的片把语义正确的片挤出 top5（q013 实测）。权重从 1.0 → 0.1 → 0.05 一路压下来，到 0.05 才在 25 题上不再掉点。
- 所以默认 `hybrid-enabled: false`；混合检索的价值要在"专有名词/编号/错误码"多的语料上才体现——这是接下来要验证的假设，不是现在的结论。
- bad case 归因记得住两条：q013 是 BM25 挤掉正确片（B 组独有）；q005 召回到了正确片段但模型因"来源疑似串库"而拒答，属生成端保守，不是检索问题。

## 7. 每一步为什么这么做（工程决策记录）

1. **先核实环境再写方案**：JDK 21.0.11 / Maven 3.9.16 / 无 Docker、无 Ollama → 只能走云端 API，向量模型另找（DeepSeek 只有 chat 没有 embedding，硅基流动 `BAAI/bge-m3` 是 OpenAI 兼容）。
2. **embedding 维度写配置，不调 `dimensions()`**：该方法会真发一次 HTTP，启动就强依赖外部 API，401 时服务起不来。
3. **embedding 的 base-url 不带 `/v1`**：Spring AI 内部会拼 `/v1/embeddings`，带了就 404。
4. **入库异步化 + 虚拟线程**：解析 PDF、调 embedding 是秒级到几十秒的操作，同步接口会把 HTTP 线程占住；异步还能让前端显示真实进度。
5. **按内容 hash 判增量**：重复上传返回 `SKIPPED`，避免每次上传都全量重建（钱和时间都省）。
6. **片仓库与向量库分离**：向量库不能枚举，就不能做"删一篇文档只删它的片"；事实来源必须是自己的 jsonl，向量库随时可重建。
7. **相对过滤而非绝对阈值**：换一批文档不用重新手调；但只对向量相似度成立，重排后必须撤掉这层（否则 5 条上下文被砍成 1 条，实测 relevance 0.146 vs 0.12）。
8. **BM25 加文档频率降噪**：df 超过 25% 的二元字组（"的是""我们""可以"）不参与打分，否则高频噪声词盖过关键词。
9. **重排异常降级为原顺序**：外部 rerank 挂了不能把整个问答链路拖死。
10. **评测先怀疑指标再怀疑系统**：三次改指标（按文件名 → 按片内答案 → LLM 判卷），前两版都"测了个寂寞"；这是 L3 最容易踩的坑。

## 8. 已知局限

- 语料只有 250 片，评测集 25 条已饱和（A 组满分），多跳集 10 条同样饱和（固定链路与 Agent 都 10/10）——指标饱和本身就是结论：这套语料区分不出"多查一次"的收益。要进一步验证 Agent 需要更大的语料和更依赖工具的问题。
- `SimpleVectorStore` 是内存 + 文件快照，百万级片要换向量库（Milvus/pgvector），这层的接口已经隔离好了。
- 无 OCR：扫描版 PDF 切出 0 片；无权限体系，`?sources=` 只是硬过滤，不是租户隔离。
- Agent 有手写 ReAct 和原生 FC 两版，都能跑；但都只在本机内存里做会话，没有跨实例共享。
- BM25 每次变更整体重建，语料大了要换成增量索引。

## 9. 下一步（L4/L5）

- **L4 体验与工程边界**：多轮 query rewrite、SSE 断线重连、限流与配额、按 `sources` 做租户/权限、成本账（token 计量）、失败重试与幂等。
- **L5 规模化**：换 pgvector/Milvus、切片级缓存、异步批量 embedding、离线评测接 CI。

## 10. 回来怎么验证（5 分钟）

```powershell
cd D:\workplace\MyAiLearn
& "D:\Program Files\maven\maven-3.9.16\bin\mvn.cmd" -q clean package -DskipTests
& "C:\Program Files\Java\jdk-21\bin\java.exe" -jar target\ai-rag-1.0.0.jar   # 日志应看到 index loaded: 250 chunks
```

> 这台机器上 `java` / `mvn` 都不在 PATH，必须用绝对路径；直接 `Start-Process java` 会报"系统找不到指定的文件"。

1. 打开 `/upload.html`：上传一个 `.md`/`.pdf`，应立即返回 taskId、进度条走完、文档列表多一项。
2. 打开 `/chat.html`：问"整机保修期是多久？"，应有流式回答 + 引用卡；控制台执行 `document.querySelectorAll('input[type=file]').length` 应为 `0`。
3. `GET /api/kb/debug/retrieve?q=当前限流统计的窗口粒度`：应看到 vector/bm25/fused 三段，top1 是精确 Q&A 片。
4. `POST /api/eval/run` 后轮询 `/api/eval/status`：约 4 分钟出四组指标，报告落到 `D:/edu-rag-data/eval/`。
5. 问答页点开「深度检索 Agent」，问"你的知识库里收录了哪些文档？"：气泡顶部应出现"思考过程 · N 步"，答案应正好 3 个文档、片数与侧栏一致；点开面板能看到它第 1 步调了 `list_documents`。
6. `GET /api/agent/tools`：应返回 4 个工具及各自的 description。
7. `POST /api/eval/agent` 后轮询 `/api/eval/agent/status`：约 3 分钟出对照报告 `D:/edu-rag-data/eval/report-agent-*.md`（10 题 × 2 组）。
8. `node scripts\smoke.js`：5 条断言（索引统计 / 保修期 / 单词「耗材」 / Agent 文档清单 / 原生 FC）全绿，非 0 退出即回归失败。
9. 重启一次：日志应显示从快照加载，**没有** embedding 调用日志。

> 注意：换切分策略或换 embedding 模型后，必须删 `data/` 再启动，否则新旧片 id 对不上。
>
> `docs/` 是**入库目录**，里面任何 `.md/.pdf` 重启都会被灌进知识库。开发文档请放 `docs/_xxx.md`（下划线开头不参与索引，见 `IngestService.ingestDocsDir`），或者干脆不放 `docs/`。

## 11. 已验证

- `mvn clean package` 通过；启动 2~3s，`index loaded: 225 chunks` + `vector snapshot loaded`，重启 0 次 embedding
- 首次全量入库、重复上传 `changed:false`、改内容后重建、单文档删除（源文件同步删除）全部实测通过
- 异步入库：221ms 返回 taskId，后台重建 406ms（`SUCCESS`）
- 三页 + 3 css + 3 js 全部 200；`chat.html` 内 `input[type=file]` 数量为 0
- 消融评测四组跑通，报告含指标表 + 逐题 bad case 明细
- 真实链路：250 片、单问 0.8~2.9s 出答案，引用相关度与来源正确
- Agent：`/api/agent/stream` 事件序列 `step×N → observe×N → citations → token×N → done` 实测通过；3~5 步、5.2~10.5s；10 条多跳题 10/10，与固定链路 D 组持平（+135% 耗时）；工具型问题（文档清单）固定链路答错、Agent 答对
- 页面：Agent 开关切换、思考过程面板展开/折叠、引用卡与"查可信度"在 1440px 下渲染正常
- 原生 FC：`/api/agent/fc/stream` 事件 `tool → citations → token×N → done`（无 step，框架不给 thought）；三向对照 10/10、忠实度 0.90、平均 6860ms、2.5 次工具调用
- `?v=11` 企业化改版：三页侧栏/顶栏/页头/表格全部重写；`chat.html` 零 file input、`upload.html` 唯一 1 个；390px 下侧栏转顶部条、表格自动收起两列
- prompt 版本徽标：CDP 实测 `answer v2 · react v1`，1440px 下与顶栏"已索引"标签并排不换行
- 企业化改版后 `scripts\smoke.js` 仍 5/5（改的是壳，链路没动）
- M4 回归 `report-20261208-0919.md`：四组 25/25、零 bad case（`bm25Weight=0.05` 后 B 组不再掉点）
- `?v=13` 三入口 = 三页面：首页三张入口卡直通 `chat.html` / `knowledge.html` / `ops.html`；`knowledge.html` 新建（指标卡 250/3/83、上传区块、文档表、权限与审计 5 条能力表 + 最近问答流水）；`ops.html` 子导航 4 项 + `#fill` 知识补全；四页侧栏统一为 工作台 / 问答工作台 / 知识管理 / 运营与评测；390px 无横向溢出（宽表进 `.table-scroll`）
- 反馈闭环实测：问答页点踩 → `localStorage.rag.feedback.v1` → `ops.html#trace` 显示"共 1 条，其中差评 1 条"
- 四页静态资源全部 200，控制台零异常；`chat.html`/`ops.html`/`index.html` 的 `input[type=file]` 均为 0，只有 `upload.html` 有 1 个
