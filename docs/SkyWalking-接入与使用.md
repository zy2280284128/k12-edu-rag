# SkyWalking 接入与使用说明

本项目（ai-rag，JDK 21 + Spring Boot 3.5.x）已接入 Apache SkyWalking，六个微服务全部挂载探针，调用链、端点指标、JVM 指标都能在本地界面上看到。

- APM 服务端：SkyWalking OAP + UI **10.2.0**（`infra\sw\apache-skywalking-apm-bin`）
- Java 探针：**9.8.0**（`infra\sw\skywalking-agent`）
- 存储：PostgreSQL `127.0.0.1:5432/skywalking`（独立库，与业务库隔离）
- 界面：<http://localhost:8088>（端口避开网关 8080）

![SkyWalking 服务总览](SkyWalking-服务总览.png)

图中六个服务（`api-gateway` / `auth-service` / `knowledge-service` / `chat-service` / `customer-service` / `eval-service`）均已注册，Apdex、成功率、响应时间、端点排行都是实采数据。

## 1. 端口与角色

| 组件 | 端口 | 说明 |
| --- | --- | --- |
| OAP gRPC | 11800 | 探针上报入口，服务启动参数里指向这里 |
| OAP HTTP | 12800 | GraphQL 查询入口（`/graphql`），UI 与脚本都调它 |
| UI | 8088 | 浏览器界面；**默认是 8080，与 api-gateway 冲突，已改 8088** |

端口要改就改 `scripts\sw-start.ps1`：UI 端口是参数 `-UiPort`，OAP 端口改 `infra\sw\apache-skywalking-apm-bin\config\application.yml` 的 `core.default.*Port`（改完对应改探针的 `SW_OAP_ADDR`）。

## 2. 启停顺序

SkyWalking 是旁路系统，先起它、再起业务服务，链路才是从第一条请求开始就完整：

```powershell
cd D:\workplace\MyAiLearn

.\scripts\sw-start.ps1      # 1. OAP（等 11800/12800 就绪）-> UI（等 8088 返回 200）
.\scripts\start-all.ps1     # 2. 六个业务服务，自动挂探针
```

停止按相反顺序：

```powershell
.\scripts\stop-all.ps1
.\scripts\sw-stop.ps1
```

常用变体：

| 命令 | 用途 |
| --- | --- |
| `.\scripts\sw-start.ps1 -OnlyOap` | 只采数据，不开界面 |
| `.\scripts\sw-start.ps1 -OnlyUi` | 只补开界面（OAP 在跑） |
| `.\scripts\sw-start.ps1 -UiPort 8090` | 换 UI 端口 |
| `.\scripts\sw-stop.ps1 -OnlyUi` | 只停界面 |
| `.\scripts\start-all.ps1 -NoAgent` | 业务服务不带探针启动（排障用） |

进程号记在 `logs\sw-pids.json`（OAP、UI）和 `logs\pids.json`（六个业务服务）。日志：`infra\sw\apache-skywalking-apm-bin\logs\skywalking-oap-server.log`、`skywalking-webapp.log`，以及 `logs\sw-oap.out.log`、`logs\sw-ui.err.log`。

## 3. 服务是怎么挂上去的

`scripts\start-all.ps1` 在拼 java 命令行时插入三行参数，不改任何业务代码：

```text
-javaagent:<项目>\infra\sw\skywalking-agent\skywalking-agent.jar
-Dskywalking.agent.service_name=<模块名>
-Dskywalking.collector.backend_service=127.0.0.1:11800
```

服务名直接用模块名（`knowledge-service`、`chat-service`……），与 `-Only` 参数、日志文件名保持一致，界面上不用二次对照。

三个开关：

- `$env:SW_AGENT_HOME`：探针目录，默认 `infra\sw\skywalking-agent`
- `$env:SW_OAP_ADDR`：OAP 地址，默认 `127.0.0.1:11800`（OAP 换机器时改这里）
- `-NoAgent`：整批跳过探针

探针目录不存在时脚本只打印一行提示、照常启动，不会因为 APM 缺失把业务挡在门外。

手动单起某个服务时，把三个参数加在 `-jar` 之前即可：

```powershell
java "-javaagent:D:\workplace\MyAiLearn\infra\sw\skywalking-agent\skywalking-agent.jar" `
     "-Dskywalking.agent.service_name=chat-service" `
     "-Dskywalking.collector.backend_service=127.0.0.1:11800" `
     -jar chat-service\target\chat-service-1.0.0.jar
```

**网关要多做一步**：`api-gateway` 是 Spring Cloud Gateway（WebFlux/Netty，没有 Tomcat）。这两个插件出厂放在 `optional-plugins` 里，已经移到 `plugins` 目录，否则网关只有 Redis 之类的零散 span、没有 `/api/chat/stream` 这样的入口 span，浏览器到后端的链路会断在网关：

```text
apm-spring-cloud-gateway-4.x-plugin-9.8.0.jar
apm-spring-webflux-6.x-plugin-9.8.0.jar
```

以后升级探针包，记得重新把这两个 jar 挪到 `plugins`，再重启网关。

## 4. 界面怎么用

左侧菜单从上到下：服务总览、拓扑、告警、设置；顶部「Service / Topology / Trace / Log」是当前服务的四个视图。

进入后的固定路径：

1. `Service` 页签 → 六大指标卡片（Apdex、成功率、平均响应、每分钟调用量）→ 下方服务列表，点服务名进详情
2. 服务详情 → 端点（Endpoint）排行：哪个接口慢、哪个接口在报错，一眼看到
3. `Topology` 页签 → 服务依赖拓扑，箭头方向就是调用方向
4. `Trace` 页签 → 按耗时/时间筛链路，点进去看逐 span 瀑布图
5. `Log` 页签 → 关联日志（本项目暂未接入应用日志采集，见第 8 节）

读数的两个经验：

- **`/api/chat/stream` 是 SSE 长连接**，一次请求持续几十秒，会把网关的平均响应时间拉到五位数毫秒。判断"变慢"要看端点级的 P75/P90，别看这个平均值。
- **端点成功率 0%、耗时几十毫秒的条目**，通常是路径打错或请求体不对的探测请求（比如对着 `POST /api/cs/chat` 发请求，而 `customer-service` 只暴露 `POST /api/cs/turn`）。先核对网关路由，再判断是不是业务故障。

## 5. 一条真实链路的读法

`POST /api/chat/stream` 打一次问答，这条链路共 36 个 span（api-gateway 16、chat-service 9、knowledge-service 11），关键节点节选：

| 服务 | 类型 | 端点 | 说明 |
| --- | --- | --- | --- |
| api-gateway | Entry | `/api/chat/stream` | 网关入口，鉴权 + 路由 |
| api-gateway | Exit | `Lettuce/GET` | 读 Redis 里的 token_version |
| api-gateway | Exit | `SpringCloudGateway/sendRequest` | 转发到 chat-service |
| chat-service | Entry | `POST:/api/chat/stream` | 通过 `CROSS_PROCESS` 挂到网关那一段下面 |
| chat-service | Exit | `/internal/scope/resolve`、`/internal/retrieve` | 调 knowledge-service 算可见范围、召回切片 |
| knowledge-service | Entry | `POST:/internal/retrieve` | pgvector 检索（`retrieval/pg_vector/...`） |
| knowledge-service | Exit | `PostgreSQL/JDBC/PreparedStatement/...` | 慢 SQL 一查就有 |
| chat-service | Exit | `/v1/chat/completions` | 模型调用，耗时就吃在这里 |

判断跨服务链路通不通，只看一件事：下游服务的 Entry span 上有没有 `CROSS_PROCESS` 引用。有，就是一条完整链路；没有，说明上下文没传过去（中间有未经探针的客户端、异步线程池、或网关插件没开）。

实测结论：`api-gateway → chat-service → knowledge-service` 全链路贯通；`auth-service`、`customer-service`、`eval-service` 也都有各自的入口 span 与下游 span。

## 6. 常用查询（脚本化验证）

OAP 的 GraphQL 在 `http://127.0.0.1:12800/graphql`，UI 也代理了一份（`http://127.0.0.1:8088/graphql`）。

```powershell
# 版本自检
$body = '{"query":"{ version }"}'
Invoke-RestMethod 'http://127.0.0.1:12800/graphql' -Method Post -ContentType 'application/json' -Body $body

# 当天注册了哪些服务
$q = @{ query = 'query{ getAllServices(duration:{start:"2026-12-10 0000", end:"2026-12-10 2359", step:DAY}) { id name layers } }' } | ConvertTo-Json -Compress
Invoke-RestMethod 'http://127.0.0.1:12800/graphql' -Method Post -ContentType 'application/json' -Body $q
```

10.x 的查询条件跟老版本不一样，两个坑：`queryDuration` 的字段是 `start` / `end`（不是 `stop`）；`queryBasicTraces` 必须带 `queryOrder` 和 `paging`。

## 7. 排障清单

| 现象 | 先查什么 |
| --- | --- |
| UI 打开是空白页 / 提示连不上 OAP | `logs\sw-ui.err.log`；`http://127.0.0.1:12800/graphql` 是否返回 version |
| 服务列表里少了某个服务 | 该服务启动日志开头是否有 `skywalking-agent`；`infra\sw\skywalking-agent\logs\skywalking-api.log` 里的 `backend_service` 地址对不对 |
| 有服务、没链路 | 网关是否缺 `spring-cloud-gateway` / `spring-webflux` 插件；下游 Entry span 有没有 `CROSS_PROCESS` |
| OAP 启动很慢（3 分钟以上） | 首次启动要在 PG 里建 135 张表，属正常；建完之后再启动只需几十秒 |
| OAP 起不来，日志里是 JDBC 报错 | PG 库 `skywalking` 是否存在、`config\secrets.env` 的 `CS_PG_*` 是否可用 |
| UI 端口被占 | `.\scripts\sw-start.ps1 -UiPort 8090`，或先 `sw-stop.ps1` |
| 上报量大、PG 写入变慢 | 下调探针采样：`-Dskywalking.agent.sample_n_per_3_secs=300`（默认每个 3 秒采 1 条） |

## 8. 数据、容量与现状边界

- 存储：PG `skywalking` 库，135 张表、当前约 25 MB（空载一周内不会明显增长）
- 保留期：链路明细 **3 天**（`SW_CORE_RECORD_DATA_TTL`），指标 **7 天**（`SW_CORE_METRICS_DATA_TTL`），都可在 `config\application.yml` 或环境变量里调
- 采样：默认每 3 秒每服务 1 条链路；单条链路最多 300 span
- 告警：`config\alarm-settings.yml` 保留了官方默认规则，但没配 webhook，**当前不会真的发出通知**
- 日志采集：`Log` 页签还空着，需要业务侧接 logback/log4j2 的 SkyWalking appender（`activations` 里已有 `apm-toolkit-logback-1.x-activation`）
- 体积：`infra\sw` 约 411 MB（含发行包 tar.gz 与探针），不参与打包、不提交到业务代码里

## 9. 想再往前一步

- **存储换 Elasticsearch / BanyanDB**：PG 存储够用但查询在数据量大时会变慢，长期留存建议换 ES；改 `SW_STORAGE` 与对应连接参数即可，探针不用动
- **告警接出去**：在 `alarm-settings.yml` 的 `webhooks` 填飞书机器人地址，规则模板改用 `alarm-message-templates`，就能做到"接口错误率超阈值推到群里"
- **日志与链路对齐**：日志格式里加 `[%tid]`（`apm-toolkit-logback-1.x-activation` 提供 `TraceIdPatternLogbackLayout`），`Log` 页签按 traceId 反查日志
- **生产部署**：OAP 与 UI 都不要暴露在公网；探针的 `backend_service` 指向内网 OAP 集群地址（`server-clusters.yml` 配多节点）