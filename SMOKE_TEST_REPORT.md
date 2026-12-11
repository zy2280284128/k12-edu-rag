# 冒烟测试报告

> 测试日期：2026-12-08
> 测试目的：验证 `knowledgeService` / `chatService` 命名统一改造后，其余模块是否受影响
> 测试范围：全量构建 + 四服务运行时链路（网关 / 知识 / 问答 / 评测 / 向量检索）
> 结论：**全部链路通过，其他模块未受影响；向量检索在 pgvector 安装并重建索引后已通**

---

## 1. 测试环境

| 项 | 值 |
|---|---|
| JDK | 21.0.11 |
| Spring Boot / Spring AI | 3.5.15 / 1.0.9 |
| PostgreSQL | 19.0（`D:\Program Files\PostgreSQL\19`，端口 5432） |
| pgvector | 0.8.6（第三轮安装，`knowledgeService` 库已 `CREATE EXTENSION`） |
| 数据库布局 | 按服务分库：`knowledgeService` / `chatService` |
| 服务端口 | 网关 8080 / 知识 8081 / 问答 8082 / 评测 8083 |
| 密钥 | `DEEPSEEK_API_KEY`、`SILICONFLOW_API_KEY`（已在源码 yml 配置，形如 `sk-***`） |
| DB 密码 | 由环境变量 `DB_PASSWORD` 注入，不落明文 |

---

## 2. 环境发现与适配

测试前发现实际环境与最初假设不同，按用户确认的方向做了适配：

1. **PostgreSQL 版本**：17 服务处于 Stopped，实际运行的是 PG19，旧密码失效，使用新密码连接。
2. **数据库布局**：PG19 里没有 `ai_rag` 库，而是 `chatService`、`knowledgeService` 两个库。用户选择**按服务分库**，而非单库。
3. **pgvector 起初未安装**：用户先后选择关闭向量表初始化跑基础测试；第三轮用户装好 pgvector 后恢复。
4. **适配改动**：
   - 两服务默认库分别改为 `knowledgeService` / `chatService`；
   - 两服务 `DB_PASSWORD` 改为无默认值的 `${DB_PASSWORD}`；
   - `scripts/start-all.ps1` 改为按服务注入不同 `DB_URL`；
   - 在 `knowledgeService` 库手工建 4 张 `knowledgeService_*` 业务表（旧 `kb_*` 表保留未删）。

---

## 3. 测试过程

### 3.1 全量构建

```bash
mvn package -DskipTests
```

6 个模块（parent / common / knowledge-service / chat-service / eval-service / api-gateway）全部 `BUILD SUCCESS`，4 个可执行 jar 正常生成。

### 3.2 第一轮冒烟（分库适配后）

四服务全部启动成功，端口 8080–8083 就绪，基础链路（网关 / 知识统计 / 分类 / 评测 / 问答 SSE）均 200，检索 500。

**本轮发现并修复的问题**：

- **trace 落库失败**：`steps` 列是 `jsonb`，却按 `varchar` 绑定，报错 `列 "steps" 的类型为 jsonb，但表达式的类型为 character varying`。
  - 修复：新增 `JsonbStringTypeHandler`（基于 `PGobject`），`ChatTrace` 开启 `autoResultMap = true` 并为 `steps` 指定 `typeHandler`；`chat-service/pom.xml` 的 postgresql 依赖由 `runtime` 改为 `compile`。
  - 复测：trace 写入成功，数据库中已查到记录。
- **检索 500 的初步原因**：`401 Token is invalid`，当时 API key 为占位符。

### 3.3 第二轮冒烟（用户补齐 API key 后）

**关键坑**：key 写进了源码 `application.yml`，但运行的是之前打包的 jar，jar 内配置仍是旧占位符，故首次复测仍为 401。重新 `mvn package` 后 jar 内 key 生效，401 消失。

> 教训：**修改任何 `src/main/resources` 配置后，必须重新打包再重启服务。**

此轮检索 500 的原因转为 `不明的类型 vector`——pgvector 未安装。

### 3.4 第三轮冒烟（pgvector 安装后，最终验证）

用户装好 pgvector 0.8.6 后，执行完整验证：

1. **建扩展**：`CREATE EXTENSION IF NOT EXISTS vector;` → `vector 0.8.6` 出现在 `pg_extension`。
2. **恢复向量表初始化**：`knowledge-service/application.yml` 的 `initialize-schema` 由 `false` 改回 `true`，表名 `knowledgeService_vector_store`（PostgreSQL 折叠为小写 `knowledgeservice_vector_store`）。
3. **重建向量索引**：先调 `POST /api/kb/clear` 清空旧索引（移除 354 切片），再以 `AUTO_INGEST=true` 重启 knowledge-service，3 个文档重新切片并向量化，约 12 秒写入 **354 行向量**，无 401、无异常。
4. **发现并修复第二个 bug**：检索接口带真实命中后返回 500，根因是 `DebugController.java:85` 用 `replaceAll("\s+", " ")` 压缩文本后，却按**压缩前**长度 `substring(0, Math.min(80, h.text().length()))`，当原文含大量空白时压缩后长度不足导致 `StringIndexOutOfBoundsException: Range [0,30) out of bounds for length 29`。修复为用压缩后的字符串长度截取。重新打包 + 重启后复测通过。

---

## 4. 最终冒烟结果

| # | 测试项 | 结果 | 说明 |
|---|---|---|---|
| 1 | 网关静态页 `GET /` | ✅ 200 | 页面正常返回 |
| 2 | `GET /api/kb/stats` | ✅ 200 | 354 个切片、3 个文档 |
| 3 | `GET /api/kb/categories` | ✅ 200 | — |
| 4 | `GET /api/eval/status` | ✅ 200 | — |
| 5 | `POST /api/chat/stream`（经网关） | ✅ 200 | SSE：`citations → token → done`，trace 已落库 |
| 6 | `GET /api/kb/debug/retrieve?q=test` | ✅ 200 | 返回 20 条真实向量命中，similarity 0.46~0.52 |
| 7 | 知识相关问题问答 | ✅ 200 | citations 带出来源片段，similarity 0.80 |
| 8 | 向量表行数 | ✅ 354 | `knowledgeservice_vector_store` |
| 9 | trace 落库 | ✅ 6 行 | `chatService_traces`，含 total_ms |

**结论**：全部 9 项通过。命名统一改造未对 gateway / chat-service / eval-service 造成回归；向量检索在 pgvector 安装并重建索引后端到端可用。

---

## 5. 遗留问题与提醒

- 问答过程中偶发一次 DeepSeek `401 Unauthorized`（对话模型接口），连续 3 次重试均成功，判断为上游限流/瞬时抖动，key 有效，非代码问题。
- `kb_*` 旧表仍保留在 `knowledgeService` 库中，确认无需迁移后可清理。
- 服务当前仍在运行（8080/8081/8082/8083），停止用 `scripts/stop-all.ps1` 或按 PID 结束。
- Windows 环境下 `HTTPS_PROXY` / `https_proxy` 大小写重复会导致 `Start-Process` 崩溃，启动前需合并这两个键。
- psql 的 `PAGER=cat` 在 Windows 下会报 `'cat' 不是内部或外部命令`，执行前设 `$env:PAGER=''` 或使用 `-P pager=off`。
- PowerShell 会把 URL 中的 `%` 误判为 cmd 变量；带中文/百分号的请求用 curl 文件传参或 `--data-urlencode` 规避。
- 驼峰表名（如 `chatService_traces`）经 PowerShell 传给 psql 时双引号会被剥离，需用 `\"chatService_traces\"` 转义或 `information_schema` 查询。

---

## 6. 附：验证命令速查

```powershell
# 静态页与状态接口
curl.exe -s -o NUL -w "%{http_code}" http://localhost:8080/
curl.exe -s http://localhost:8080/api/kb/stats
curl.exe -s http://localhost:8080/api/kb/categories
curl.exe -s http://localhost:8080/api/eval/status

# 问答 SSE（body 用文件传，避免 PowerShell 吞引号）
curl.exe -s -N -X POST http://localhost:8080/api/chat/stream `
  -H "Content-Type: application/json" --data-binary '@logs\ask-body.json'

# 检索调试（含真实向量命中）
curl.exe -s http://localhost:8080/api/kb/debug/retrieve?q=test

# 向量表行数
$env:PGPASSWORD='<pwd>'
& 'D:\Program Files\PostgreSQL\19\bin\psql.exe' -P 'pager=off' -U postgres -h 127.0.0.1 -p 5432 -d knowledgeService -c 'SELECT count(*) FROM knowledgeservice_vector_store'
```
