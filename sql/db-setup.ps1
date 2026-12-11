# PostgreSQL 初始化：建库（按服务分库） + pgvector 扩展 + 业务表 + 就绪验证
#
# 用法：
#   $env:PGPASSWORD='<你的密码>'; .\sql\db-setup.ps1
#   或先把密码写进 config/secrets.env 的 DB_PASSWORD，再加 -UseSecretsFile
#
# 与原版的差异（原版这些都是坑）：
#   1. 写死了 PG17 的安装路径，实际环境是 PG19，脚本一跑就找不到 psql；
#   2. 写死了明文数据库密码；
#   3. 建的是单库 ai_rag，而服务实际按 knowledgeService / chatService 分库，
#      跑完等于没建对表。

param(
    [string]$PgBin = "",
    [string]$PgHost = "127.0.0.1",
    [int]$PgPort = 5432,
    [string]$PgUser = "postgres",
    [switch]$UseSecretsFile
)

$ErrorActionPreference = "Stop"
$ROOT = Split-Path -Parent $PSScriptRoot

# ---------- 1. 密钥 ----------
if ($UseSecretsFile) {
    $secrets = Join-Path $ROOT "config\secrets.env"
    if (Test-Path $secrets) {
        foreach ($line in Get-Content -LiteralPath $secrets) {
            $t = $line.Trim()
            if ($t -eq "" -or $t.StartsWith("#")) { continue }
            $i = $t.IndexOf("="); if ($i -le 0) { continue }
            if ($t.Substring(0, $i).Trim() -eq "DB_PASSWORD") {
                $env:PGPASSWORD = $t.Substring($i + 1).Trim()
            }
        }
    }
}
if (-not $env:PGPASSWORD) {
    throw "缺少 PGPASSWORD。先执行 `$env:PGPASSWORD='<密码>'，或用 -UseSecretsFile 读取 config/secrets.env"
}
$env:PGSSLMODE = "disable"
$env:PAGER = ""   # Windows 上没有 cat，psql 分页会报错

# ---------- 2. 定位 psql（不再写死版本号） ----------
if (-not $PgBin) {
    $candidates = Get-ChildItem "D:\Program Files\PostgreSQL","C:\Program Files\PostgreSQL" -Directory -ErrorAction SilentlyContinue |
        Sort-Object Name -Descending |
        ForEach-Object { Join-Path $_.FullName "bin" }
    $PgBin = $candidates | Where-Object { Test-Path (Join-Path $_ "psql.exe") } | Select-Object -First 1
}
if (-not $PgBin -or -not (Test-Path (Join-Path $PgBin "psql.exe"))) {
    throw "找不到 psql.exe。请用 -PgBin 'D:\Program Files\PostgreSQL\19\bin' 指定"
}
$PSQL = Join-Path $PgBin "psql.exe"
$READY = Join-Path $PgBin "pg_isready.exe"
Write-Host "使用 psql：$PSQL"

function Invoke-Psql([string]$db, [string]$sql) {
    & $PSQL -U $PgUser -h $PgHost -p $PgPort -d $db -v ON_ERROR_STOP=1 -P pager=off -tAc $sql
    if ($LASTEXITCODE -ne 0) { throw "psql 执行失败（db=$db, sql=$sql）" }
}

# ---------- 3. 连通性 ----------
Write-Host "== 1/5 检查 PostgreSQL 是否响应 =="
& $READY -h $PgHost -p $PgPort
if ($LASTEXITCODE -ne 0) {
    throw "PostgreSQL 未就绪。请先启动实例（services.msc → postgresql-x64-<版本>，或用 pg_ctl start -D <data 目录>）"
}

# ---------- 4. 建库 ----------
Write-Host "== 2/5 建库 knowledgeService / chatService / customerService =="
foreach ($db in @("knowledgeService", "chatService", "customerService")) {
    $exists = Invoke-Psql "postgres" "SELECT 1 FROM pg_database WHERE datname='$db'"
    if ($exists -ne "1") {
        Write-Host "  创建 $db"
        & $PSQL -U $PgUser -h $PgHost -p $PgPort -d postgres -v ON_ERROR_STOP=1 -c "CREATE DATABASE `"$db`""
        if ($LASTEXITCODE -ne 0) { throw "创建数据库 $db 失败" }
    } else {
        Write-Host "  $db 已存在"
    }
}

# ---------- 5. pgvector + 业务表 ----------
Write-Host "== 3/5 knowledgeService：pgvector 扩展 + 业务表 =="
& $PSQL -U $PgUser -h $PgHost -p $PgPort -d knowledgeService -v ON_ERROR_STOP=1 -c "CREATE EXTENSION IF NOT EXISTS vector;"
if ($LASTEXITCODE -ne 0) {
    throw "CREATE EXTENSION vector 失败：pgvector 未安装到该实例。请先安装 pgvector（或用已带 pgvector 的镜像/发行版）"
}
& $PSQL -U $PgUser -h $PgHost -p $PgPort -d knowledgeService -v ON_ERROR_STOP=1 -P pager=off -f (Join-Path $ROOT "sql\knowledge-schema.sql")
if ($LASTEXITCODE -ne 0) { throw "knowledge-schema.sql 执行失败" }

Write-Host "== 4/5 chatService / customerService：业务表 =="
& $PSQL -U $PgUser -h $PgHost -p $PgPort -d chatService -v ON_ERROR_STOP=1 -P pager=off -f (Join-Path $ROOT "sql\chat-schema.sql")
if ($LASTEXITCODE -ne 0) { throw "chat-schema.sql 执行失败" }

& $PSQL -U $PgUser -h $PgHost -p $PgPort -d customerService -v ON_ERROR_STOP=1 -P pager=off -f (Join-Path $ROOT "sql\customer-schema.sql")
if ($LASTEXITCODE -ne 0) { throw "customer-schema.sql 执行失败" }

# ---------- 6. 验证 ----------
Write-Host "== 5/5 验证 =="
& $PSQL -U $PgUser -h $PgHost -p $PgPort -d knowledgeService -P pager=off -c "SELECT extname, extversion FROM pg_extension WHERE extname='vector';"
& $PSQL -U $PgUser -h $PgHost -p $PgPort -d knowledgeService -P pager=off -c "SELECT tablename FROM pg_tables WHERE schemaname='public' ORDER BY tablename;"
& $PSQL -U $PgUser -h $PgHost -p $PgPort -d chatService -P pager=off -c "SELECT tablename FROM pg_tables WHERE schemaname='public' ORDER BY tablename;"
& $PSQL -U $PgUser -h $PgHost -p $PgPort -d customerService -P pager=off -c "SELECT tablename FROM pg_tables WHERE schemaname='public' ORDER BY tablename;"

Write-Host "`n数据库就绪。下一步：.\scripts\start-all.ps1" -ForegroundColor Green