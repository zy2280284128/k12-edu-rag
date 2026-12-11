# =============================================================================
# 远端三库初始化（PostgreSQL 建库建表 / MySQL 建库建表灌数据 / Redis 连通性校验）
#
# 用法：
#   .\sql\cs\setup-remote.ps1                      # 全部走默认值（密码读 config/secrets.env）
#   .\sql\cs\setup-remote.ps1 -SkipMysql           # 只做 PG
#
# 为什么要这个脚本：三套库分属三个产品，各写各的初始化步骤最容易漏掉其中一个，
# 漏掉的后果不是报错，而是"页面看着正常、个性化数据永远是空"。
#
# 密码来源：优先环境变量，其次 config/secrets.env（该文件已被 .gitignore 忽略）。
# 不要在命令行里直接传明文密码——Windows 会把整条命令记进 PowerShell 历史。
# =============================================================================

param(
    [string]$PgHost = "127.0.0.1",
    [int]$PgPort = 5432,
    [string]$PgUser = "postgres",
    [string]$PgDatabase = "customerService",

    [string]$MyHost = "127.0.0.1",
    [int]$MyPort = 3306,
    [string]$MyUser = "admin",

    [string]$RedisHost = "127.0.0.1",
    [int]$RedisPort = 6379,

    [switch]$SkipMysql,
    [switch]$SkipRedis
)

$ErrorActionPreference = "Stop"
$ROOT = Split-Path -Parent (Split-Path -Parent $PSScriptRoot)   # 项目根
$HERE = $PSScriptRoot
$SECRETS = Join-Path $ROOT "config\secrets.env"

# ---------------------------------------------------------------- 1. 读密码
function Read-Secret([string]$name) {
    $v = [Environment]::GetEnvironmentVariable($name)
    if ($v) { return $v }
    if (Test-Path $SECRETS) {
        foreach ($line in Get-Content -LiteralPath $SECRETS) {
            $t = $line.Trim()
            if ($t -eq "" -or $t.StartsWith("#")) { continue }
            $i = $t.IndexOf("=")
            if ($i -le 0) { continue }
            if ($t.Substring(0, $i).Trim() -eq $name) { return $t.Substring($i + 1).Trim() }
        }
    }
    return $null
}

$PgPass = Read-Secret "CS_PG_PASSWORD"
if (-not $PgPass) { $PgPass = Read-Secret "DB_PASSWORD" }
if (-not $PgPass) { throw "缺少 PostgreSQL 密码：请在 config/secrets.env 里配置 CS_PG_PASSWORD" }

$MyPass = Read-Secret "CS_MYSQL_PASSWORD"
$RedisPass = Read-Secret "CS_REDIS_PASSWORD"

# ---------------------------------------------------------------- 2. psql
function Find-Psql {
    $roots = @("D:\Program Files\PostgreSQL", "C:\Program Files\PostgreSQL")
    $hit = Get-ChildItem $roots -Directory -ErrorAction SilentlyContinue |
        Sort-Object Name -Descending |
        ForEach-Object { Join-Path $_.FullName "bin\psql.exe" } |
        Where-Object { Test-Path $_ } | Select-Object -First 1
    if (-not $hit) { throw "找不到 psql.exe，请安装 PostgreSQL 客户端或指定 -PgBin" }
    return $hit
}
$PSQL = Find-Psql
$env:PGPASSWORD = $PgPass
$env:PGSSLMODE = "disable"
$env:PAGER = ""
Write-Host "使用 psql: $PSQL"

function Invoke-Psql([string]$db, [string[]]$psqlArgs) {
    # 参数名别用 $args：它是 PowerShell 自动变量，传进来会被吞掉，
    # 结果 psql 少了 -c 就去读 stdin，脚本挂在那儿等输入。
    & $PSQL -h $PgHost -p $PgPort -U $PgUser -d $db -v ON_ERROR_STOP=1 -P pager=off @psqlArgs
    if ($LASTEXITCODE -ne 0) { throw "psql 失败（db=$db）" }
}

# ---------------------------------------------------------------- 3. PostgreSQL
Write-Host "== 1/4 PostgreSQL: 建库 $PgDatabase =="
# 注意：psql 没查到行时没有输出，PowerShell 里 [string]$null 仍是 $null，
# 直接 .Trim() 会炸；先用 -join 收敛成字符串再 trim。
$exists = ((& $PSQL -h $PgHost -p $PgPort -U $PgUser -d postgres -tAc "SELECT 1 FROM pg_database WHERE datname='$PgDatabase'") -join '').Trim()
if ($exists -ne "1") {
    Invoke-Psql "postgres" @("-c", "CREATE DATABASE `"$PgDatabase`"")
    Write-Host "  已创建"
} else {
    Write-Host "  已存在"
}

Write-Host "== 2/4 PostgreSQL: 建表（工单 / 评价 / 问答日志） =="
Invoke-Psql $PgDatabase @("-f", (Join-Path $HERE "01-pg-customer-service.sql"))

# ---------------------------------------------------------------- 4. MySQL
if (-not $SkipMysql) {
    Write-Host "== 3/4 MySQL: 建库 cs + 客户/套餐/账单 =="
    if (-not $MyPass) { throw "缺少 MySQL 密码：请在 config/secrets.env 里配置 CS_MYSQL_PASSWORD" }

    $repo = "D:\Program Files\maven\repository"
    $jar = Get-ChildItem $repo -Recurse -Filter "mysql-connector-j-*.jar" -ErrorAction SilentlyContinue |
        Where-Object { $_.Name -notmatch "sources|javadoc" } |
        Sort-Object Name -Descending | Select-Object -First 1
    if (-not $jar) { throw "本地 Maven 仓库里没有 mysql-connector-j，无法在无客户端的情况下执行 SQL" }

    $java = "C:\Program Files\Java\jdk-21\bin\java.exe"
    if (-not (Test-Path $java)) { $java = "java" }

    & $java -cp $jar.FullName (Join-Path $HERE "MysqlRunner.java") `
        $MyHost $MyPort $MyUser $MyPass (Join-Path $HERE "02-mysql-cs.sql")
    if ($LASTEXITCODE -ne 0) { throw "MySQL 初始化失败" }
} else {
    Write-Host "== 3/4 MySQL: 跳过（-SkipMysql） =="
}

# ---------------------------------------------------------------- 5. Redis
if (-not $SkipRedis) {
    Write-Host "== 4/4 Redis: 连通性 =="
    try {
        $c = New-Object Net.Sockets.TcpClient
        $c.Connect($RedisHost, $RedisPort)
        $s = $c.GetStream()
        $w = New-Object IO.StreamWriter($s)
        $w.NewLine = "`r`n"; $w.AutoFlush = $true
        if ($RedisPass) {
            $w.WriteLine("AUTH $RedisPass")
            Start-Sleep -Milliseconds 150
        }
        $buf = New-Object byte[] 512
        $n = $s.Read($buf, 0, 512)
        $reply = [Text.Encoding]::ASCII.GetString($buf, 0, $n).Trim()
        if ($reply -match "PONG|OK") { Write-Host "  Redis 可用（$RedisHost`:$RedisPort）" }
        else { throw "Redis 返回 $reply" }
        $c.Close()
    } catch {
        throw "Redis 不可用：$($_.Exception.Message)"
    }
} else {
    Write-Host "== 4/4 Redis: 跳过（-SkipRedis） =="
}

Write-Host "`n三库初始化完成。" -ForegroundColor Green