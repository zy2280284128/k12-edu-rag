# 代码审查与整改记录

审查对象：`D:\workplace\MyAiLearn`（四服务微服务改造版）
审查时间：2026-12-09
范围：`common` / `knowledge-service` / `chat-service` / `eval-service` / `api-gateway` 全部 Java 源码 + 配置 + 脚本 + SQL

---

## 0. 先说结论

**架构方向是对的**：按数据所有权切分（知识域只在 knowledge-service、会话域只在 chat-service）、
`common` 只放 DTO、内部 RPC 走 `/internal/**` 而不走网关，这些都站得住。
之前那次改造遗留的问题不在"分层"，而在**边界收尾**：配置、脚本、SQL 三处还停在单体思维，
加上若干"能跑但每请求都在浪费"的实现细节。

本次共修 **22 项**（P0 全部、P1 全部、P2 中 3 项，另加跑通验证阶段由实测暴露的 3 项），
全量 `mvn clean package` 通过，**四个服务已全部启动并端到端跑通**：冒烟脚本 12/12、
会话与 trace 落库、混合检索 + 重排、评测集 100 次判卷（4 变体 × 25 条）全部实测通过。

值得特别说明的是：最后 3 项缺陷**都不是读代码能看出来的**，是"真跑一遍"才暴露的——
一个只有在特定检索内容命中时才触发的模板渲染误判（直接把 2/100 条评测打成 503）、
一个 405 被兜成 500 的框架异常分支、一个用 `-Only` 单起服务时把 PID 文件冲掉的脚本副作用。
这也是为什么这类改造必须跑到"评测集跑完"为止，而不是"接口 200 就算通"。

---

## 1. 本次修改清单

### P0 · 会直接导致"跑起来但不对"的问题

| # | 位置 | 问题 | 处理 |
|---|---|---|---|
| 1 | `knowledge-service/application.yml`、`chat-service`、`eval-service` | 模型密钥硬编码。knowledge 里是**真实 key**（`sk-8da8...`、`sk-oihj...`）；chat/eval 里是 `sk-placeholder`，环境没配就每次问答 401，且现象是"服务正常、回答报鉴权失败"，极难定位 | 三处统一改 `${DEEPSEEK_API_KEY}` / `${SILICONFLOW_API_KEY}` **无默认值**，缺了在启动期就报错；真实值移入 `config/secrets.env`（已 gitignore），由启动脚本加载 |
| 2 | `sql/schema.sql` | 一份脚本混装 knowledge 与 chat 两个库的 DDL，注释还写着 `-d ai_rag`。按它执行必然只建到一个库，另一个服务启动后 `relation does not exist` | 拆成 `sql/knowledge-schema.sql` + `sql/chat-schema.sql`；`schema.sql` 改为纯说明入口 |
| 3 | `sql/db-setup.ps1` | 写死 `PostgreSQL\17\bin`（实际是 19）、写死明文密码 `hsknrr608`、建单库 `ai_rag` | 重写：自动探测版本目录、密码只从 `PGPASSWORD`/`secrets.env` 取、按服务建两个库、装 vector 扩展、跑两份 DDL 并验证结果 |
| 4 | `scripts/start-all.ps1` | ① 起完不等就绪，网关先起就会把请求打到空上游；② `$env:DB_URL = $null` 依赖 PowerShell 隐性删变量行为；③ `$ROOT` 写死绝对路径；④ 不加载密钥 | 重写：载入 `secrets.env` → 校验 `DB_PASSWORD` → 端口占用检查 → 顺序启动 + 就绪轮询（knowledge 240s，其余 90~120s）→ 失败即打印日志尾部并中止 → PID 落 `logs/pids.json` |
| 5 | `scripts/stop-all.ps1` | `$pid = $c.OwningProcess` —— `$pid` 是 PowerShell **只读自动变量**，赋值必抛异常；而脚本把 `ErrorActionPreference` 设成 `SilentlyContinue`，于是每轮静默失败，脚本却照样打印"已停止全部微服务" | 改用 `$procId`，先按 `pids.json` 精确停，再按端口兜底，最后如实报告停掉几个 |

### P1 · 正确性与性能缺陷

| # | 位置 | 问题 | 处理 |
|---|---|---|---|
| 6 | `knowledge-service/retrieval/HybridRetriever` | `keywordHits` 与 `fuse` 每次检索都 `indexStore.all()` **全表加载所有切片**建 `Map`，然后用它查 5 条正文。354 片时是每请求一次全表扫描 + 350+ 次对象/文本拷贝 | `Bm25Index` 直接持有 `Chunk` 正文与来源，新增 `chunk(id)`；两处改为内存取，**检索路径上不再有 DB 往返**。同时合并了 `keywordHits`/`fuse` 里重复的 BM25 遍历逻辑 |
| 7 | `chat-service/service/RagChatServiceImpl` | 开了 rerank 时先取一轮不重排候选，再带 `rerank=true` **重新取一次**——同一个 query 做了两遍 embedding + 两遍检索 RPC | 第一次调用就带 `rerank` 标志，删掉第二段；少一次上游往返与一次外部向量化调用 |
| 8 | `chat-service/retrieval/ContextAssembler` | 合并相邻片段的判断带 `&& !s.merged`，导致**只能合并两片**。而 800/350 切分下一段答案跨三片很常见，于是上下文里出现 0+1、2 两个块，中间重叠区被重复喂给模型 | 去掉 `merged` 标志，仅靠 `endSeq + 1 == seq` 判断，支持链式拼接 |
| 9 | `knowledge-service/service/IngestServiceImpl` | 先 `replaceSource` 提交切片，再 `vectorStore.add`；向量写入失败时库里留下"有片无向量"的文档——统计和 BM25 算得到、检索永远命中不到，属最难排查的半成功状态 | 加补偿：向量写入异常时回滚该文档切片、重建 BM25、抛出带文档名的人话异常 |
| 10 | `knowledge-service/service/IngestTaskServiceImpl` | `tasks` 只 put 不删，长期运行/反复上传会一直涨（慢泄漏） | 加 `MAX_TASKS=200` 上限，超了按 `startedAt` 淘汰已结束任务，RUNNING 不动 |
| 11 | `knowledge-service/controller/RpcController` | ① `debug=true` 时先 `retrieve()` 再 `debug()`，同一个 query 完整检索**两遍**；② `GET /internal/chunks` 无分页无上限地吐出全量正文（354 片 ≈ 300KB），而调用方从未实现，只剩风险；③ 入参不校验，空 query 直接 NPE | ① debug 只跑一次并复用结果；② 删除该接口（按 id 取的 `/internal/chunks/{id}` 保留）；③ query 空则 400 |
| 12 | `chat-service/controller/ChatController` | 自带一个 `@PostMapping("/internal/ask")`，实际落在 `/api/internal/ask`：不在网关路由表里（没人能调），且与 `InternalRpcController` 重复实现、两处超时还不一致（90s vs 120s） | 删除僵尸接口，内部问答只保留 `/internal/ask` 一份 |
| 13 | `chat-service/client/KnowledgeClient` | 用 `sk-placeholder` 之外，错误语义也粗糙：knowledge 挂掉时把 `WebClientRequestException` 原样抛给 SSE，前端只看到英文堆栈；4xx 业务文案（如"分类下还没有已入库文档"）也被压平 | 统一 `call()` 包装：4xx 保留业务原文（并转 400），5xx/连不上转"知识服务不可用（xxx），请确认 knowledge-service(8081) 已启动"。同时删掉无人调用的 `chunks()` |
| 14 | `knowledge-service` / `chat-service` 异常处理 | knowledge 只有 `IllegalArgumentException` + `Exception` 两个 handler，`ResponseStatusException(400)`（scope 解析就在抛它）和框架 4xx 全被兜成 500；chat 干脆没有 advice，返回 Spring 默认 error 体 | knowledge 补 `ResponseStatusException` / `ErrorResponseException` / `MaxUploadSizeExceededException`（→413）；chat 新增同名 `GlobalExceptionHandler`，两处共用 `ApiError` 契约与同一份 JSON 形状 |
| 15 | `api-gateway`（无错误处理） | 上游连不上时返回 **500 + 整段 Netty 堆栈**。对使用者来说"知识服务没启动"和"网关自己空指针"长得一模一样 | 新增 `GatewayErrorHandler`：连不上 → `503 UPSTREAM_UNAVAILABLE`、超时 → `504 UPSTREAM_TIMEOUT`、框架 4xx 保留原码，响应体与各服务 `ApiError` 对齐 |
| 16 | `eval-service/service/EvalServiceImpl` | `aggregate` 直接 `byId.get(r.id()).expected_sources()`：数据集里 id 写错/重复/漏字段就 NPE，且抛在后台线程里，前端只看到状态卡在 RUNNING；另外两处报告路径一处绝对一处相对 | 改为按"缺字段则跳过该用例"处理；`equal` 前先判空；报告路径统一 `toAbsolutePath()` |

### P2 · 架构收尾

| # | 位置 | 问题 | 处理 |
|---|---|---|---|
| 17 | `knowledge-service/pom.xml` | 为拿一个 `OpenAiEmbeddingModel` 引了 `spring-ai-starter-model-openai`，连带自动装配 ChatModel，于是知识服务被迫依赖一个它根本用不到的 `DEEPSEEK_API_KEY` | 换成库依赖 `spring-ai-openai`（embedding 本来就由 `EmbeddingConfig` 手工装配）。实测：移除后上下文照常装配，启动不再需要对话模型密钥 |
| 18 | `application.yml` × 3 | `spring.ai.openai` 在 knowledge 里是死配置（没有 ChatModel 消费者） | 删除，并在注释里写清"本服务不装配对话模型" |
| 19 | 工程化 | 没有 `.gitignore`（密钥目录、target、logs 全裸奔）；没有可复跑的冒烟脚本 | 新增 `.gitignore`；新增 `scripts/smoke-test.ps1`（12 条用例，覆盖网关/知识/聊天/评测，退出码可直接接 CI） |

### 跑通验证阶段新暴露的问题（读代码看不出来，只有实跑才现形）

| # | 位置 | 问题 | 处理 |
|---|---|---|---|
| 20 | `knowledge-service` / `chat-service` 的 `GlobalExceptionHandler` | 冒烟用例打出一个真实缺陷：`HttpRequestMethodNotSupportedException`（如把 `GET /api/kb/debug/retrieve` 用 POST 调）**只实现 `ErrorResponse` 接口、不继承 `ErrorResponseException`**，因此没被框架 4xx 分支接住，掉进 `Exception` 兜底变成 **500**。表现是"调错方法"看起来像"服务内部出错"，排查方向会完全跑偏 | 两个 advice 的 `Exception` 兜底里加 `if (e instanceof ErrorResponse er)` 分支，用 `er.getStatusCode()` 保留原状态码；冒烟脚本补一条 "POST 调 GET 接口应 405 而不是 500" 的断言锁住这个行为 |
| 21 | `chat-service/prompt/PromptRegistry.render` | 最隐蔽的一个：原来是在**渲染结果**里找残留 `{{` 来判定"变量没传全"。但检索到的正文里完全可能含 `{{x}}` 这种字面量（知识库里就有讲模板语法的文档），于是把正常请求判成缺变量并抛 `IllegalStateException` → `/internal/ask` 返回 503 → **评测 100 条里稳定挂 2 条**，而且只在检索命中特定文档时复现，看日志像是"上游偶发不可用"，极易被误判为网络抖动 | 改为**只校验模板本身**的占位符（`{{\s*([A-Za-z0-9_.\-]+)\s*}}`），缺变量才报错；替换改为**单遍正则扫描** + `Matcher.quoteReplacement`，顺带堵住"某个变量的值里含 `{{question}}` 被二次替换"的模板注入 |
| 22 | `scripts/start-all.ps1` | 用 `-Only chat-service` 单起一个服务时，末尾用 `$started \| ConvertTo-Json` **整体覆盖** `pids.json`，另外三个仍在运行的服务记录被冲掉；此后 `stop-all.ps1` 只能靠端口兜底，一旦服务换过端口就漏停 | 改为与已有记录**合并**（同名替换、进程已消失的丢弃），再写回；同时 `-Only` 模式下只检查被选中服务的端口，不再对另外三个端口刷"可能起不来"的误报 |

---

## 2. 端到端实测记录（全部真实执行）

运行环境：Windows，PostgreSQL 19.0（`127.0.0.1:5432`，服务端二进制在 `D:\pg19\bin`，数据目录沿用 `D:\Program Files\PostgreSQL\19\data`），
库 `knowledgeService`（354 切片）/ `chatService`。

| 阶段 | 命令 / 操作 | 结果 |
|---|---|---|
| 数据库自检 | `.\scripts\db-start.ps1 -CheckOnly` | 正确识别 `D:\pg19` 为可用实例、`D:\Program Files\PostgreSQL\19` 为不完整安装 |
| 数据库启动 | `.\scripts\db-start.ps1` | "数据库已在 127.0.0.1:5432 正常响应，无需启动"，退出码 0（不再误判"没在跑"而二次启动撞 `postmaster.pid`） |
| 全量构建 | `mvn -B -DskipTests clean package` | BUILD SUCCESS，6 模块全过 |
| 服务启动 | `.\scripts\start-all.ps1` | knowledge 8081 → chat 8082 → eval 8083 → gateway 8080 依次就绪，`pids.json` 记录 4 条 |
| 冒烟 | `.\scripts\smoke-test.ps1` | **12/12 通过，0 失败** |

冒烟 12 条明细：

| # | 用例 | 实测值 |
|---|---|---|
| 1 | `GET /`（网关首页） | 200，16562 字节 |
| 2 | `GET /不存在的路径` | 404 + 统一错误体（不是默认 error 页） |
| 3 | `GET /api/kb/stats` | `totalChunks=354` |
| 4 | `GET /api/kb/documents` | 3 篇 |
| 5 | `GET /api/kb/debug/retrieve` 三路召回 | vector=20 / bm25=19 / fused=20 |
| 6 | 同上接口用 POST 调 | **405 已保留**（回归 #20） |
| 7 | `POST /internal/retrieve` 空 query | 400（入参校验生效） |
| 8 | `GET /api/prompt/list` | 9 个提示词 |
| 9 | `GET /api/chat/history` 空会话 | 空数组（不是 500） |
| 10 | `POST /api/chat/stream` | SSE 事件 `citations` → `token`（79 次）→ `done` |
| 11 | `POST /internal/ask` | 200，answer 89 字 / citations 1 条（评测判卷依赖此接口） |
| 12 | `GET /api/eval/status` | `status=IDLE` |

定向验证（冒烟之外单独跑）：

| 场景 | 结果 |
|---|---|
| `/api/chat/citations` 用 GET 调 | 405，且**是 405 不是 500**（同一个 #20 的回归验证） |
| 混合检索 + 重排同时开 | 1 条 citations / 63 次 token / 正常 `done`（证明 #7 去掉二次检索后链路无回归） |
| 多轮会话持久化 | 2 轮共 4 条消息正确落库；DB 中 `messages=12` |
| trace 落库 | `/api/trace/recent` 返回 route / rewrite / retrieve / filter 四步；retrieve 141ms、total 1695ms，"5 pieces → 3 blocks"（证明 #8 的链式合并生效）；DB 中 `traces=13` |
| 模板变量回归（#21） | 复现原失败问题"注册中心里的服务实例什么时候会自动下线？" → 修复前 503，修复后 **200 / 5 条引用** |

评测（`POST /api/eval/run`，4 变体 × 25 条 = 100 次判卷，约 14 分钟）：

- 状态 `DONE`，`done=100/100`，无 error；报告：`D:\file\konwledge\eval\report-20261209-1049.md`

| 组 | 混合检索 | 重排 | Recall@5 | 答案正确率 | 忠实度 | 无答案正确率 | P95 | 平均耗时 |
|---|---|---|---|---|---|---|---|---|
| A 向量基线 | 关 | 关 | 0.67 | 0.67 | 0.72 | 1.00 | 2887ms | 2196ms |
| B 混合检索 | 开 | 关 | 0.67 | 0.67 | 0.76 | 1.00 | 5245ms | 2833ms |
| C 重排 | 关 | 开 | 0.62 | 0.62 | 0.64 | 1.00 | 5720ms | 3435ms |
| D 混合 + 重排 | 开 | 开 | 0.62 | 0.62 | 0.80 | 1.00 | 4548ms | 3205ms |

怎么读这组数字（重要，别被"分数低"误导）：

1. **低分主要是语料不匹配，不是链路问题。** 数据集里 19 条 `fact` 题的标准来源写的是 `示例文档-产品手册.md`（问答内容围绕"整机保修期 / 电池保修 / 客服电话"），而库里实际只有 3 篇文档：RAG 实施方案、面试题知识库、RAG 知识点全景——**产品手册根本不在库里**。模型老老实实回答"资料中未找到"，忠实度正常、无答案判定为真，属于正确行为。要提分应当补文档，不是改代码。
2. **重排在这批语料上是负收益**：C 组 Recall 0.62 < A 组 0.67，P95 却从 2887ms 涨到 5720ms。混合检索（B）Recall 与基线持平、延迟 +29%。结论是默认 `hybrid=false, rerank=false` 是当前最合理的配置——代码里的默认值本来就是这样，这次实测只是把它从"猜"变成了"有数据支撑"。
3. **无答案正确率 1.00 要谨慎看**：数据集中 `no_answer` 只有 4 条，四组全过，样本太少，不足以说明拒答能力。

---

## 3. 发现但本次未改的问题（附原因）

按"改动收益 / 回归风险"排序。这些都值得做，但都要动到线程模型或并发语义，属于必须能反复回归才敢动的改动，建议排在有时间跑完整评测的时候做。

1. **`IndexStoreImpl.replaceSource` 的锁与事务边界错位**
   方法上是 `synchronized` + `@Transactional`，但代理是在**进入方法前**开事务、**返回后**才提交。
   锁在提交前就释放了，并发上传同一文件时，第二个线程可能在第一个线程提交前读到旧数据。
   正确做法是把锁提到事务外层（如 `@Transactional` 方法内部再调 `synchronized` 的私有方法，或用数据库唯一约束兜底）。
   目前单机低频上传，实际未触发。

2. **`chat-service` 同时是 servlet 又是 reactive**
   依赖里 `starter-web` 与 `starter-webflux` 并存（Boot 选 servlet），但 controller 用 `WebClient.block()`
   阻塞 Tomcat 线程，又返回 `Flux<ServerSentEvent>` 交给 MVC 的 reactive 适配层。能跑，但线程模型是混的。
   干净的做法：检索改 `RestClient`（同步）、SSE 改 `SseEmitter`，然后彻底去掉 webflux。
   这属于"值一次重构"的改动，不适合在当前无法回归的环境下动。

3. **`EvalServiceImpl` 是 `synchronized` 单例**
   `runAll` / `runAgentCompare` / `runFcCompare` 三个方法都锁在同一对象上，而 controller 用三个独立
   `AtomicBoolean` 判重，于是可以"三个都显示 RUNNING、实际排队串行"。并发判重与应用锁不一致，建议统一为一把锁。

4. **启动时同步入库拖慢就绪**
   `StartupIngestConfig` 在 `ApplicationRunner` 里同步跑 `ingestDocsDir`，`AUTO_INGEST` 默认 `true`。
   文档一多（或 embedding 慢）启动就要几十秒，这也是启动脚本给 knowledge 留 240s 的原因。
   建议改成启动后异步执行 + 暴露入库进度。

5. **硬编码阈值散落在策略层**
   `RagChatServiceImpl` 里 `0.55`（短查询拯救的相似度门槛）、`0.85`（相对过滤下限）都是字面量。
   这类"调参靠改代码重打包"的常量应下沉到 `AppProperties`，否则做消融实验时要反复构建。

6. **`RuntimeFlags` 在两个服务各有一份，语义还不一致**
   knowledge 的 `flags.rerank` 只用于展示，真实的 rerank 走 `RetrieveRequest.rerank`；chat 的 `/internal/flags`
   没有任何读方（eval 的 `resetFlags()` 是无参 POST，等于空操作）。要么删掉，要么统一成一处可观测开关。

7. **旧单体残留**
   仓库根仍有 `src/`（旧单体全套源码）与根 `target/ai-rag-1.0.0.jar`。父 POM 是 `pom` 打包，它们**不参与构建**，
   但会干扰 IDE 索引、全局搜索和新人判断。确认不需要回滚后建议删除——我**没有**动它们，因为那是你的源码。

8. **`/internal/**` 无鉴权且监听 0.0.0.0**
   单机靠"网关不转发"来隔离，多机部署必须加内网 ACL 或 mTLS。

9. **`D:/file/konwledge` 拼写**
   `konwledge` 少了一个 `w`。现在改会牵动 `KB_HOME` 默认值与已有数据目录，性价比低，仅记录。

---

## 4. 改动前后行为对照（便于回归）

| 场景 | 改动前 | 改动后 |
|---|---|---|
| 上游服务未启动，访问 `/api/kb/*` | 500 + Netty 堆栈 | 503 + `UPSTREAM_UNAVAILABLE` 统一 JSON |
| knowledge 挂掉时提问 | SSE error 事件里是英文异常 | SSE error 事件里是"知识服务不可用（…），请确认 knowledge-service(8081) 已启动" |
| 分类下没有文档时提问 | 400 被吞成 500 | 400 + 业务原文 |
| 用错 HTTP 方法调接口（如 POST 调 GET 接口） | 500 | 405 |
| 检索命中含 `{{x}}` 的正文时提问 | 503（"存在未填充变量"） | 200，`{{x}}` 作为普通文本传给模型 |
| `-Only` 单起一个服务后看 `pids.json` | 只剩 1 条，其余服务丢 PID | 与已有记录合并，4 条都在 |
| 开 rerank 提问 | 2 次检索 RPC + 2 次 embedding | 1 次 |
| 检索任意 query | 1 次全表加载（`indexStore.all()`） | 0 次（走内存 BM25 索引） |
| 三片连续命中 | 合并成 2 块，重叠区重复 | 合并成 1 块 |
| 向量写入失败 | 留下有片无向量的脏文档 | 回滚切片 + 明确报错 |
| `stop-all.ps1` | 静默失败，打印"已停止" | 如实报告停止数量 |
| 新库初始化 | 单库 `ai_rag`，另一个服务缺表 | 两个库各自建表并验证 |

---

## 5. 数据库：从阻塞到跑通（已解决）

首轮审查时数据库起不来，当时判断是"服务端二进制缺失"。结论仍然成立，但**不是唯一路径**——本机其实有一套可用的服务端：

- `D:\Program Files\PostgreSQL\19`：只有**客户端工具**，缺 `postgres.exe` / `pg_ctl.exe` 和 12 个依赖 DLL（`psql.exe` 直接 `0xC0000135` 崩溃）。`lib\vector.dll` 在，数据目录 `data\` 完好。两个 Windows 服务（`postgresql-x64-19` / `-17`）都是 Stopped 且 ImagePath 指向已不存在的 exe。
- `D:\pg19\`：绿色版服务端二进制（`postgres.exe` / `pg_ctl.exe` 齐全），以 `-D "D:/Program Files/PostgreSQL/19/data"` 启动，复用原数据目录，监听 `127.0.0.1:5432`。这就是现在实际在跑的那一套。

围绕这个"二进制在一处、数据在另一处"的布局，`scripts/db-start.ps1` 做了这些事（都是实跑暴露后补的）：

1. 定位实例：先看运行中的 `postgres` 进程命令行解析 `-D`，找不到再扫 `D:\pgXX`、`Program Files\PostgreSQL` 等候选目录，按版本号匹配数据目录；
2. 探活：有 `pg_isready` 就用退出码，没有就退化为 TCP 探端口——**不能用 Program Files 里那个缺 DLL 的 `pg_isready`**，它会崩、退出码非 0，导致"库明明在跑却判定没跑"并二次启动撞 `postmaster.pid`；
3. `-CheckOnly` 只体检不启动，可以单独确认哪套安装完整；
4. PG 日志读取用 `-Encoding oem`（否则中文乱码）。

现在四步收尾命令（全部已跑通）：

```powershell
.\scripts\db-start.ps1                 # 已在跑则直接返回，不会重复启动
mvn clean package -DskipTests
.\scripts\start-all.ps1                # 载入 secrets.env → 端口检查 → 顺序起 + 就绪轮询
.\scripts\smoke-test.ps1               # 12 条用例，期望全绿
```

遗留（需要管理员权限，你已授权，本轮已处理完）：

- ✅ **已恢复成 Windows 服务**：`postgresql-x64-19` 现在 `Running / Automatic`，ImagePath 指向 `D:\Program Files\PostgreSQL\19\bin\pg_ctl.exe runservice -D "...\data"`，账号 `NT AUTHORITY\NetworkService`。
  具体动作：停临时实例 → 从 `D:\pg19\bin` 补齐 14 个缺失文件（14/14 成功，且两套 bin 是同一 19.0 版本、无大小冲突）→ 删除僵尸服务 `postgresql-x64-17` → 删除计划任务 `PostgreSQL19 AutoStart`（避免服务与登录自启双启动）→ `Start-Service`。
  自检用**装回目录里的 psql**（之前它因缺 DLL 直接崩溃）：`19.0 | vector 0.8.6 | 5 张表`，退出码 0。数据无迁移，行数不变。
- `D:\pg19\` 这 68 个文件我**保留着没删**，作为"服务起不来时的手动兜底"（`start-db.bat` 一套仍可用）。确认服务稳定一段时间后可以整个删掉，删之前先确认 `postgresql-x64-19` 是 Automatic 且能开机自启。

> 注：`scripts/db-start.ps1` 在有服务托管时会直接探活返回"已在 127.0.0.1:5432 正常响应，无需启动"；非管理员下若服务停了，它仍能走 `D:\pg19` 二进制这条兜底路径起库，不需要每次都要管理员。

---

## 6. 一句话建议

链路已经能跑通，接下来优先级是：**网关加熔断/超时收敛**（knowledge 慢时 chat 的 30s 超时会一直占着 Tomcat 线程），
以及**补一份产品手册类文档进知识库**——评测低分的主因是语料对不上问题，不是检索或生成不行，补完再跑一次评测就能拿到有意义的分差。
其余（第 3 节那 9 条）都是打磨，分层可以放心往上加功能。