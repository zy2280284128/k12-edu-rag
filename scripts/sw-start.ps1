# SkyWalking（OAP + UI）一键启动脚本 (Windows / PowerShell 7)
# 前置：JDK 21、PostgreSQL 已建库 skywalking、发行包已解压到 infra\sw\apache-skywalking-apm-bin
#
# 用法：
#   .\scripts\sw-start.ps1              # 起 OAP，等它就绪后再起 UI
#   .\scripts\sw-start.ps1 -OnlyOap     # 只起 OAP（只采数据、不开界面）
#   .\scripts\sw-start.ps1 -OnlyUi      # 只起 UI（OAP 已在跑）
#   .\scripts\sw-start.ps1 -UiPort 8088 # 改 UI 端口
#
# 端口：OAP gRPC 11800 / OAP HTTP 12800 / UI 8088（避开本项目的 8080 网关）
# 存储：PostgreSQL，库名默认 skywalking，连接信息取自 config\secrets.env 的 CS_PG_*
# 停止：scripts\sw-stop.ps1

param(
    [switch]$OnlyOap,
    [switch]$OnlyUi,
    [int]$UiPort = 8088
)

$ErrorActionPreference = "Stop"
$ROOT = Split-Path -Parent $PSScriptRoot
$SW_HOME = Join-Path $ROOT "infra\sw\apache-skywalking-apm-bin"
$AGENT_HOME = Join-Path $ROOT "infra\sw\skywalking-agent"
$LOG_DIR = Join-Path $ROOT "logs"
$SW_LOG_DIR = Join-Path $SW_HOME "logs"
$PID_FILE = Join-Path $LOG_DIR "sw-pids.json"
$DB_NAME = if ($env:SW_DB_NAME) { $env:SW_DB_NAME } else { "skywalking" }

$JAVA = if ($env:JAVA_HOME -and (Test-Path (Join-Path $env:JAVA_HOME "bin\java.exe"))) {
    Join-Path $env:JAVA_HOME "bin\java.exe"
} else { "java" }

if (-not (Test-Path $SW_HOME)) {
    throw "找不到 $SW_HOME。请先把 apache-skywalking-apm-bin 解压到 infra\sw 下"
}

# ---------- 1. 载入 config/secrets.env（已存在的环境变量优先） ----------
$secretsFile = Join-Path $ROOT "config\secrets.env"
if (Test-Path $secretsFile) {
    $loaded = 0
    foreach ($line in Get-Content -LiteralPath $secretsFile) {
        $t = $line.Trim()
        if ($t -eq "" -or $t.StartsWith("#")) { continue }
        $i = $t.IndexOf("=")
        if ($i -le 0) { continue }
        $k = $t.Substring(0, $i).Trim()
        $v = $t.Substring($i + 1).Trim()
        if (-not [Environment]::GetEnvironmentVariable($k, "Process")) {
            [Environment]::SetEnvironmentVariable($k, $v, "Process")
            $loaded++
        }
    }
    Write-Host "已载入 config/secrets.env（$loaded 项）"
}

# ---------- 2. OAP：存储指向远端 PostgreSQL ----------
$pgHost = if ($env:CS_PG_HOST) { $env:CS_PG_HOST } else { "127.0.0.1" }
$pgPort = if ($env:CS_PG_PORT) { $env:CS_PG_PORT } else { "5432" }
$env:SW_STORAGE = if ($env:SW_STORAGE) { $env:SW_STORAGE } else { "postgresql" }
$env:SW_JDBC_URL = if ($env:SW_JDBC_URL) { $env:SW_JDBC_URL } else { "jdbc:postgresql://${pgHost}:${pgPort}/$DB_NAME" }
$env:SW_DATA_SOURCE_USER = if ($env:SW_DATA_SOURCE_USER) { $env:SW_DATA_SOURCE_USER } else { $env:CS_PG_USER }
$env:SW_DATA_SOURCE_PASSWORD = if ($env:SW_DATA_SOURCE_PASSWORD) { $env:SW_DATA_SOURCE_PASSWORD } else { $env:CS_PG_PASSWORD }

New-Item -ItemType Directory -Force -Path $LOG_DIR, $SW_LOG_DIR | Out-Null

function Test-Port([int]$p) {
    return $null -ne (Get-NetTCPConnection -LocalPort $p -State Listen -ErrorAction SilentlyContinue)
}

$pids = [ordered]@{}
if (Test-Path $PID_FILE) {
    foreach ($e in @(Get-Content -LiteralPath $PID_FILE -Raw | ConvertFrom-Json)) {
        if ($e -and $e.name -and (Get-Process -Id $e.pid -ErrorAction SilentlyContinue)) { $pids[$e.name] = $e.pid }
    }
}

# ---------- 3. 启动 OAP ----------
if (-not $OnlyUi) {
    if (Test-Port 11800) {
        Write-Host "OAP 已在运行（11800 已监听），跳过启动" -ForegroundColor DarkYellow
    } else {
        $cp = "$SW_HOME\config;$SW_HOME\oap-libs\*"
        $p = Start-Process -FilePath $JAVA `
            -ArgumentList @("-Xms512M", "-Xmx1024M", "-Doap.logDir=$SW_LOG_DIR", "-cp", "`"$cp`"",
                "org.apache.skywalking.oap.server.starter.OAPServerStartUp") `
            -WorkingDirectory $SW_HOME `
            -RedirectStandardOutput (Join-Path $LOG_DIR "sw-oap.out.log") `
            -RedirectStandardError (Join-Path $LOG_DIR "sw-oap.err.log") `
            -PassThru -WindowStyle Hidden
        Write-Host ("启动 OAP          PID={0}  storage={1}  db={2}@{3}:{4}" -f $p.Id, $env:SW_STORAGE, $DB_NAME, $pgHost, $pgPort)
        $pids["oap"] = $p.Id

        # 首次启动要在 PG 里建几百张表，2~4 分钟属正常
        Write-Host "等待 OAP 就绪（首次启动建表较慢）..." -ForegroundColor DarkGray
        $deadline = (Get-Date).AddMinutes(6)
        $ok = $false
        while ((Get-Date) -lt $deadline) {
            if (-not (Get-Process -Id $p.Id -ErrorAction SilentlyContinue)) { break }
            if ((Test-Port 11800) -and (Test-Port 12800)) { $ok = $true; break }
            Start-Sleep -Seconds 3
        }
        if (-not $ok) {
            Write-Host "!! OAP 未在 6 分钟内就绪，最近日志：" -ForegroundColor Red
            Get-Content (Join-Path $SW_LOG_DIR "skywalking-oap-server.log") -Tail 30 -ErrorAction SilentlyContinue |
                ForEach-Object { Write-Host "   $_" }
            @($pids.GetEnumerator() | ForEach-Object { [pscustomobject]@{ name = $_.Key; pid = $_.Value } }) |
                ConvertTo-Json -Depth 3 | Set-Content -LiteralPath $PID_FILE -Encoding UTF8
            throw "OAP 启动失败"
        }
        Write-Host "       OAP 就绪（gRPC 11800 / HTTP 12800）" -ForegroundColor Green
    }
}

# ---------- 4. 启动 UI ----------
if (-not $OnlyOap) {
    if (Test-Port $UiPort) {
        Write-Host "UI 已在运行（$UiPort 已监听），跳过启动" -ForegroundColor DarkYellow
    } else {
        $env:SW_SERVER_PORT = "$UiPort"
        $env:SW_OAP_ADDRESS = "http://127.0.0.1:12800"
        $p = Start-Process -FilePath $JAVA `
            -ArgumentList @("-Dwebapp.logDir=$SW_LOG_DIR", "-cp", "`"$SW_HOME\webapp\skywalking-webapp.jar;$SW_HOME\webapp`"",
                "org.apache.skywalking.oap.server.webapp.ApplicationStartUp") `
            -WorkingDirectory (Join-Path $SW_HOME "webapp") `
            -RedirectStandardOutput (Join-Path $LOG_DIR "sw-ui.out.log") `
            -RedirectStandardError (Join-Path $LOG_DIR "sw-ui.err.log") `
            -PassThru -WindowStyle Hidden
        Write-Host ("启动 UI           PID={0}  port={1}" -f $p.Id, $UiPort)
        $pids["ui"] = $p.Id

        $deadline = (Get-Date).AddSeconds(90)
        $ok = $false
        while ((Get-Date) -lt $deadline) {
            if (-not (Get-Process -Id $p.Id -ErrorAction SilentlyContinue)) { break }
            try {
                $r = Invoke-WebRequest -Uri "http://127.0.0.1:$UiPort/" -TimeoutSec 3 -UseBasicParsing
                if ($r.StatusCode -eq 200) { $ok = $true; break }
            } catch { }
            Start-Sleep -Milliseconds 1500
        }
        if (-not $ok) {
            Write-Host "!! UI 未就绪，日志：logs\sw-ui.err.log" -ForegroundColor Red
        } else {
            Write-Host "       UI 就绪（http://localhost:$UiPort）" -ForegroundColor Green
        }
    }
}

@($pids.GetEnumerator() | ForEach-Object { [pscustomobject]@{ name = $_.Key; pid = $_.Value } }) |
    ConvertTo-Json -Depth 3 | Set-Content -LiteralPath $PID_FILE -Encoding UTF8

Write-Host ""
Write-Host "SkyWalking UI : http://localhost:$UiPort" -ForegroundColor Cyan
Write-Host "探针目录      : $AGENT_HOME" -ForegroundColor DarkGray
Write-Host "服务挂探针    : scripts\start-all.ps1（默认挂载，-NoAgent 可跳过）" -ForegroundColor DarkGray
Write-Host "停止          : scripts\sw-stop.ps1" -ForegroundColor DarkGray