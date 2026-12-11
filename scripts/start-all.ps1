# ai-rag 微服务一键启动脚本 (Windows / PowerShell 7)
# 前置：JDK 21、PostgreSQL（含 pgvector）、已执行 sql/ 下的建表脚本、已 mvn clean package -DskipTests
#
# 用法：
#   .\scripts\start-all.ps1                    # 读 config/secrets.env，依次启动并等待就绪
#   .\scripts\start-all.ps1 -SkipHealthCheck   # 只起不等（老行为）
#   .\scripts\start-all.ps1 -Only chat-service # 只起单个服务
#   .\scripts\start-all.ps1 -NoAgent           # 不挂 SkyWalking 探针（排障用）
#
# SkyWalking 探针：默认挂载 infra\sw\skywalking-agent，找不到 jar 时自动降级为不挂载。
#   探针目录：$env:SW_AGENT_HOME，默认 <项目>\infra\sw\skywalking-agent
#   OAP 地址：$env:SW_OAP_ADDR，默认 127.0.0.1:11800

param(
    [switch]$SkipHealthCheck,
    [switch]$NoAgent,
    [string[]]$Only = @()  # 支持 -Only chat-service,eval-service
)

$ErrorActionPreference = "Stop"
$ROOT = Split-Path -Parent $PSScriptRoot
# PATH 上的 java 可能是个 javapath 垫片（Windows 上很常见），它会再起一个真正的 java 子进程：
# 那样 Start-Process 拿到的 PID 只是垫片，kill 它并不会停掉服务。
# 优先用 JAVA_HOME 里的真身，拿不到再退回 PATH。
$JAVA = if ($env:JAVA_HOME -and (Test-Path (Join-Path $env:JAVA_HOME "bin\java.exe"))) {
    Join-Path $env:JAVA_HOME "bin\java.exe"
} else { "java" }
$LOG_DIR = Join-Path $ROOT "logs"

# ---------- SkyWalking 探针 ----------
# 挂不上探针不该拦住服务启动：jar 不存在就静默降级，日志里留一行说明即可。
$SW_AGENT_HOME = if ($env:SW_AGENT_HOME) { $env:SW_AGENT_HOME } else { Join-Path $ROOT "infra\sw\skywalking-agent" }
$SW_AGENT_JAR = Join-Path $SW_AGENT_HOME "skywalking-agent.jar"
$SW_OAP_ADDR = if ($env:SW_OAP_ADDR) { $env:SW_OAP_ADDR } else { "127.0.0.1:11800" }
$useAgent = (-not $NoAgent) -and (Test-Path $SW_AGENT_JAR)
if ($NoAgent) {
    Write-Host "SkyWalking 探针：已按 -NoAgent 跳过" -ForegroundColor DarkGray
} elseif (-not $useAgent) {
    Write-Host "SkyWalking 探针：未找到 $SW_AGENT_JAR，本次不带探针启动" -ForegroundColor DarkYellow
} else {
    Write-Host "SkyWalking 探针：$SW_AGENT_HOME -> OAP $SW_OAP_ADDR" -ForegroundColor DarkGray
}

function Resolve-JavaPid([int]$launcherPid) {
    for ($i = 0; $i -lt 10; $i++) {
        $child = Get-CimInstance Win32_Process -Filter "ParentProcessId=$launcherPid" -ErrorAction SilentlyContinue |
            Where-Object { $_.Name -like 'java*' } | Select-Object -First 1
        if ($child) { return [int]$child.ProcessId }
        Start-Sleep -Milliseconds 300
    }
    return $launcherPid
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

# ---------- 2. 前置校验 ----------
if (-not $env:DB_PASSWORD) {
    throw "缺少 DB_PASSWORD。请在 config/secrets.env 里填写，或先执行 `$env:DB_PASSWORD='<密码>'"
}
if (-not $env:DEEPSEEK_API_KEY) {
    Write-Warning "DEEPSEEK_API_KEY 为空：chat-service / eval-service 会启动失败"
}
if (-not $env:SILICONFLOW_API_KEY) {
    Write-Warning "SILICONFLOW_API_KEY 为空：knowledge-service 的入库与检索会 401"
}
if (-not $env:AUTH_JWT_SECRET -or $env:AUTH_JWT_SECRET.Length -lt 32) {
    throw "缺少 AUTH_JWT_SECRET（≥32 字节）。请在 config/secrets.env 里填写，网关与 auth-service 共用同一份"
}
if (-not $env:AUTH_DB_PASSWORD) {
    throw "缺少 AUTH_DB_PASSWORD：auth-service 连不上账号库（MySQL airag_auth）"
}
$env:DB_USER = if ($env:DB_USER) { $env:DB_USER } else { "postgres" }

# Windows 下 HTTPS_PROXY 与 https_proxy 同时存在会让 Start-Process 直接崩；
# PowerShell 环境变量大小写不敏感，只留一个大写版本。
if ($env:HTTPS_PROXY -and (Test-Path env:https_proxy)) {
    Remove-Item env:https_proxy -ErrorAction SilentlyContinue
    Write-Host "已合并重复的 https_proxy（保留 HTTPS_PROXY）"
}

# ---------- 3. 端口占用检查（只提醒，不杀进程） ----------
function Test-Port([int]$p) {
    return $null -ne (Get-NetTCPConnection -LocalPort $p -State Listen -ErrorAction SilentlyContinue)
}

$ports = [ordered]@{ "auth-service" = 8085; "knowledge-service" = 8081; "chat-service" = 8082; "customer-service" = 8084; "eval-service" = 8083; "api-gateway" = 8080 };
foreach ($kv in $ports.GetEnumerator()) {
    # -Only 只关心被选中的那个服务，其他端口被别人占着是正常情况，不该报警
    if ($Only.Count -gt 0 -and $Only -notcontains $kv.Key) { continue }
    if (Test-Port $kv.Value) {
        $conn = Get-NetTCPConnection -LocalPort $kv.Value -State Listen -ErrorAction SilentlyContinue | Select-Object -First 1
        $owner = Get-Process -Id $conn.OwningProcess -ErrorAction SilentlyContinue
        Write-Warning "端口 $($kv.Value) 已被占用（$($owner.ProcessName) PID=$($conn.OwningProcess)），$($kv.Key) 可能起不来。先跑 scripts\stop-all.ps1"
    }
}

New-Item -ItemType Directory -Force -Path $LOG_DIR | Out-Null

# ---------- 4. 启动顺序：knowledge -> chat -> customer -> eval -> gateway ----------
$services = @(
    # 鉴权必须最先起：网关一秒钟探测不到 auth-service 就会把所有人挡在登录页外
    @{ Name = "auth-service";      Jar = "auth-service\target\auth-service-1.0.0.jar";           Db = $null;              Probe = "http://localhost:8085/internal/health"; Wait = 150 },
    @{ Name = "knowledge-service"; Jar = "knowledge-service\target\knowledge-service-1.0.0.jar"; Db = "knowledgeService"; Probe = "http://localhost:8081/api/kb/stats";   Wait = 240 },
    @{ Name = "chat-service";      Jar = "chat-service\target\chat-service-1.0.0.jar";           Db = "chatService";      Probe = "http://localhost:8082/api/prompt/list"; Wait = 120 },
    # customer-service 不接 DB_URL：它同时连 PG + MySQL + Redis（远端 127.0.0.1），
    # 由 CS_PG_* / CS_MYSQL_* / CS_REDIS_* 各自注入，塞一个 DB_URL 反而误导排查
    @{ Name = "customer-service";  Jar = "customer-service\target\customer-service-1.0.0.jar";   Db = $null;              Probe = "http://localhost:8084/api/cs/health";  Wait = 120 },
    @{ Name = "eval-service";      Jar = "eval-service\target\eval-service-1.0.0.jar";           Db = $null;              Probe = "http://localhost:8083/api/eval/status"; Wait = 120 },
    @{ Name = "api-gateway";       Jar = "api-gateway\target\api-gateway-1.0.0.jar";             Db = $null;              Probe = "http://localhost:8080/";                Wait = 90 }
)

$started = @()

foreach ($s in $services) {
    if ($Only.Count -gt 0 -and $Only -notcontains $s.Name) { continue }

    $jarPath = Join-Path $ROOT $s.Jar
    if (-not (Test-Path $jarPath)) {
        throw "找不到 $jarPath，请先执行 mvn clean package -DskipTests"
    }

    # 每个服务连各自的库；不需要库的服务要把 DB_URL 显式清掉，避免继承上一个服务的值
    if ($s.Db) {
        $env:DB_URL = "jdbc:postgresql://localhost:5432/$($s.Db)?sslmode=disable"
    } else {
        Remove-Item env:DB_URL -ErrorAction SilentlyContinue
    }

    $out = Join-Path $LOG_DIR "$($s.Name).out.log"
    $err = Join-Path $LOG_DIR "$($s.Name).err.log"
    $javaArgs = @()
    if ($useAgent) {
        # 服务名直接用模块名：与日志名、脚本 -Only 参数一致，UI 里一眼能对上
        $javaArgs += "-javaagent:`"$SW_AGENT_JAR`""
        $javaArgs += "-Dskywalking.agent.service_name=$($s.Name)"
        $javaArgs += "-Dskywalking.collector.backend_service=$SW_OAP_ADDR"
    }
    $javaArgs += @("-jar", "`"$jarPath`"")
    $p = Start-Process -FilePath $JAVA -ArgumentList $javaArgs `
        -RedirectStandardOutput $out -RedirectStandardError $err `
        -PassThru -WindowStyle Hidden

    Write-Host ("启动 {0,-18} PID={1}  log={2}" -f $s.Name, $p.Id, $out)
    $runId = Resolve-JavaPid $p.Id
    $started += [pscustomobject]@{ name = $s.Name; pid = $runId; jar = $s.Jar }

    if ($SkipHealthCheck) { continue }

    # 就绪探测：探到 2xx/3xx 才继续起下一个，避免网关先起来、路由打到空上游
    $deadline = (Get-Date).AddSeconds($s.Wait)
    $ok = $false
    while ((Get-Date) -lt $deadline) {
        if (-not (Get-Process -Id $runId -ErrorAction SilentlyContinue)) { break }
        try {
            $r = Invoke-WebRequest -Uri $s.Probe -TimeoutSec 3 -UseBasicParsing
            if ($r.StatusCode -ge 200 -and $r.StatusCode -lt 400) { $ok = $true; break }
        } catch {
            # 还没起来，继续等
        }
        Start-Sleep -Milliseconds 1500
    }

    if (-not $ok) {
        Write-Host ""
        Write-Host "!! $($s.Name) 在 $($s.Wait) 秒内没有就绪，最近日志：" -ForegroundColor Red
        Get-Content -LiteralPath $out -Tail 25 -ErrorAction SilentlyContinue | ForEach-Object { Write-Host "   $_" }
        Write-Host "（进程 PID=$runId 若仍在运行，用 scripts\stop-all.ps1 统一停止）" -ForegroundColor Red
        throw "$($s.Name) 启动失败，已中止后续服务。"
    }
    Write-Host ("       {0,-18} 就绪 ({1})" -f "", $s.Probe) -ForegroundColor Green
}

# ---------- 5. 记录 PID，供 stop-all.ps1 精确停止 ----------
# 必须与已有记录合并：用 -Only 单起一个服务时，如果把整个文件覆盖掉，
# 另外三个还在跑的服务就丢了 PID，stop-all.ps1 只能靠端口兜底甚至漏停。
$pidFile = Join-Path $LOG_DIR "pids.json"
$merged = [ordered]@{}
if (Test-Path $pidFile) {
    foreach ($e in @(Get-Content -LiteralPath $pidFile -Raw | ConvertFrom-Json)) {
        if ($e -and $e.name -and (Get-Process -Id $e.pid -ErrorAction SilentlyContinue)) {
            $merged[$e.name] = $e
        }
    }
}
foreach ($e in $started) { $merged[$e.name] = $e }
@($merged.Values) | ConvertTo-Json -Depth 3 | Set-Content -LiteralPath $pidFile -Encoding UTF8
Write-Host "`nPID 已写入 $pidFile" -ForegroundColor DarkGray

# ---------- 6. 启动后校验：端口是否真的在监听 + 健康探针 ----------
# 前面的逐个探测只能证明"那一刻返回了 200"，进程随后崩掉、端口被释放是查不出来的。
# 全部起完之后再整体看一眼，才是"确实起来了"。
Write-Host ""
$rows = @()
$bad = 0
foreach ($s in $services) {
    if ($Only.Count -gt 0 -and $Only -notcontains $s.Name) { continue }

    $port = ([uri]$s.Probe).Port
    $listening = $null -ne (Get-NetTCPConnection -LocalPort $port -State Listen -ErrorAction SilentlyContinue)
    $pidOf = ($started | Where-Object { $_.name -eq $s.Name } | Select-Object -First 1).pid

    if ($SkipHealthCheck) {
        $health = "跳过"
    } else {
        try {
            $r = Invoke-WebRequest -Uri $s.Probe -TimeoutSec 3 -UseBasicParsing
            $health = if ($r.StatusCode -lt 400) { "OK $($r.StatusCode)" } else { "HTTP $($r.StatusCode)" }
        } catch {
            $health = "不可达"
        }
        if (-not $listening -or $health -notlike "OK*") { $bad++ }
    }

    $rows += [pscustomobject]@{
        服务 = $s.Name
        端口 = $port
        PID  = $pidOf
        监听 = $(if ($listening) { "是" } else { "否" })
        健康 = $health
    }
}
$rows | Format-Table -AutoSize

if ($bad -gt 0) {
    Write-Host "有 $bad 个服务未就绪，日志在 $LOG_DIR\<服务名>.out.log" -ForegroundColor Red
    exit 1
}
if (-not $SkipHealthCheck) {
    Write-Host ("全部 {0} 个服务已就绪" -f $rows.Count) -ForegroundColor Green
}

Write-Host "访问 http://localhost:8080/    停止：scripts\stop-all.ps1" -ForegroundColor Cyan