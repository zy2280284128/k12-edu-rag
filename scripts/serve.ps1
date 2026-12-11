# =============================================================================
# ai-rag 一键启停入口（Windows / PowerShell 7）
#
# 一条命令管五个服务，不用记 start-all / stop-all / 端口号：
#   .\scripts\serve.ps1 up        # 按依赖顺序起：knowledge -> chat -> eval -> gateway
#   .\scripts\serve.ps1 down      # 逆序停：gateway -> eval -> chat -> knowledge
#   .\scripts\serve.ps1 restart   # 先停再起
#   .\scripts\serve.ps1 status    # 五个服务 + 数据库的端口/进程/健康一览
#   .\scripts\serve.ps1 logs -Service chat-service   # 看某个服务的实时输出
#
# 常用组合：
#   .\scripts\serve.ps1 up -WithDb                 # 连 PostgreSQL 一起拉起来
#   .\scripts\serve.ps1 up -Only chat-service      # 只重启一个服务
#   .\scripts\serve.ps1 restart -SkipHealthCheck   # 起完不等就绪（调试时快）
#   .\scripts\serve.ps1 down -KeepIde              # 保留 IDE 里正在调试的那个服务
#
# 为什么还要留 start-all / stop-all 两个脚本：
#   它们是可以单独跑的实现（也方便 CI 直接调），serve.ps1 只是把它们编排起来，
#   不复制任何启动逻辑——两处各写一遍，早晚会不一致。
#
# 退出码：0 = 成功；1 = 失败（端口没释放 / 服务没就绪）
# =============================================================================

param(
    [Parameter(Position = 0)]
    [ValidateSet("up", "down", "restart", "status", "logs")]
    [string]$Action = "status",

    [string]$Only = "",
    [string]$Service = "",
    [switch]$SkipHealthCheck,
    [switch]$WithDb,
    [switch]$KeepIde,
    [int]$Tail = 40
)

$ErrorActionPreference = "Continue"
$ROOT = Split-Path -Parent $PSScriptRoot

$services = @(
    @{ name = "knowledge-service"; port = 8081; jar = "knowledge-service\target\knowledge-service-1.0.0.jar"; probe = "http://localhost:8081/api/kb/stats" },
    @{ name = "chat-service";      port = 8082; jar = "chat-service\target\chat-service-1.0.0.jar";           probe = "http://localhost:8082/api/prompt/list" },
    @{ name = "customer-service";  port = 8084; jar = "customer-service\target\customer-service-1.0.0.jar";   probe = "http://localhost:8084/api/cs/health" },
    @{ name = "eval-service";      port = 8083; jar = "eval-service\target\eval-service-1.0.0.jar";           probe = "http://localhost:8083/api/eval/status" },
    @{ name = "api-gateway";       port = 8080; jar = "api-gateway\target\api-gateway-1.0.0.jar";             probe = "http://localhost:8080/" }
)

function Test-Port([int]$p) {
    return $null -ne (Get-NetTCPConnection -LocalPort $p -State Listen -ErrorAction SilentlyContinue)
}

# 命令行里带 idea_rt.jar / jdwp 的，就是从 IntelliJ Run/Debug 起的，停它等于掐断调试会话
function Test-IsIdeProc([int]$procId) {
    if (-not $procId -or $procId -le 0) { return $false }
    $p = Get-CimInstance Win32_Process -Filter "ProcessId=$procId" -ErrorAction SilentlyContinue
    return ($p -and $p.CommandLine -match "idea_rt\.jar|spring-boot:run|-agentlib:jdwp")
}

function Get-PortOwner([int]$p) {
    $conn = Get-NetTCPConnection -LocalPort $p -State Listen -ErrorAction SilentlyContinue | Select-Object -First 1
    if ($conn) { return [int]$conn.OwningProcess }
    return 0
}

function Show-Status {
    $rows = @()
    foreach ($s in $services) {
        $listening = Test-Port $s.port
        $procId = if ($listening) { Get-PortOwner $s.port } else { "-" }

        $health = "—"
        if ($listening) {
            try {
                $r = Invoke-WebRequest -Uri $s.probe -TimeoutSec 2 -UseBasicParsing
                $health = if ($r.StatusCode -lt 400) { "OK" } else { "HTTP $($r.StatusCode)" }
            } catch {
                $health = "不可达"
            }
        }

        $jarPath = Join-Path $ROOT $s.jar
        $built = if (Test-Path $jarPath) { (Get-Item $jarPath).LastWriteTime.ToString("MM-dd HH:mm") } else { "未打包" }

        $rows += [pscustomobject]@{
            服务 = $s.name
            端口 = $s.port
            PID  = $procId
            监听 = $(if ($listening) { "是" } else { "否" })
            健康 = $health
            构建 = $built
        }
    }

    $dbUp = Test-Port 5432
    $rows += [pscustomobject]@{
        服务 = "postgresql"
        端口 = 5432
        PID  = $(if ($dbUp) { Get-PortOwner 5432 } else { "-" })
        监听 = $(if ($dbUp) { "是" } else { "否" })
        健康 = $(if ($dbUp) { "OK" } else { "未启动" })
        构建 = "-"
    }

    $rows | Format-Table -AutoSize

    $down = @($rows | Where-Object { $_.监听 -eq "否" -and $_.服务 -ne "postgresql" }).Count
    if ($down -eq 0) {
        Write-Host "5 个服务全部在跑，入口 http://localhost:8080/" -ForegroundColor Green
    } else {
        Write-Host "$down 个服务未运行。启动：.\scripts\serve.ps1 up" -ForegroundColor Yellow
    }
}

function Show-Logs([string]$name, [int]$lines) {
    $targets = if ($name) { $services | Where-Object { $_.name -eq $name } } else { $services }
    if (-not $targets) {
        Write-Warning "没有叫 $name 的服务。可选：$($services.name -join ', ')"
        return
    }
    foreach ($s in $targets) {
        $out = Join-Path $ROOT "logs\$($s.name).out.log"
        $err = Join-Path $ROOT "logs\$($s.name).err.log"
        Write-Host ""
        Write-Host "===== $($s.name)（$out）=====" -ForegroundColor Cyan
        if (Test-Path $out) { Get-Content -LiteralPath $out -Tail $lines } else { Write-Host "（还没有日志，服务未启动过）" }
        if ((Test-Path $err) -and (Get-Item $err).Length -gt 0) {
            Write-Host "--- stderr ---" -ForegroundColor DarkYellow
            Get-Content -LiteralPath $err -Tail 10
        }
    }
}

switch ($Action) {

    "status" { Show-Status; exit 0 }

    "logs" { Show-Logs -name $Service -lines $Tail; exit 0 }

    "up" {
        # 已经有一半在跑的时候直接起，会出现"端口被占用"的告警，最后状态真假难辨。
        # 这里先判一次，把选择权交给用户：要么 restart，要么 -Only 起单个。
        $busy = @($services | Where-Object { Test-Port $_.port })
        if ($busy.Count -gt 0 -and -not $Only) {
            Write-Host "以下端口已在监听：" -ForegroundColor Yellow
            foreach ($b in $busy) {
                $ownerId = Get-PortOwner $b.port
                $tag = if (Test-IsIdeProc $ownerId) { "  <- IDE 启动（PID=$ownerId）" } else { "（PID=$ownerId）" }
                Write-Host "  $($b.name) : $($b.port)$tag"
            }
            Write-Host "整体重启用：.\scripts\serve.ps1 restart     只补一个用：up -Only <服务名>" -ForegroundColor Yellow
            exit 1
        }

        if ($WithDb -and -not (Test-Port 5432)) {
            Write-Host "启动 PostgreSQL ..." -ForegroundColor Cyan
            & (Join-Path $PSScriptRoot "db-start.ps1")
            if ($LASTEXITCODE -ne 0) {
                Write-Host "数据库没起来，服务会连不上，已中止。" -ForegroundColor Red
                exit 1
            }
        }

        $params = @{}
        if ($Only) { $params["Only"] = $Only }
        if ($SkipHealthCheck) { $params["SkipHealthCheck"] = $true }

        try {
            & (Join-Path $PSScriptRoot "start-all.ps1") @params
        } catch {
            Write-Host "启动失败：$($_.Exception.Message)" -ForegroundColor Red
            exit 1
        }
        exit $LASTEXITCODE
    }

    "down" {
        $params = @{}
        if ($Only) { $params["Only"] = $Only }
        if ($KeepIde) { $params["SkipIde"] = $true }
        & (Join-Path $PSScriptRoot "stop-all.ps1") @params
        $code = $LASTEXITCODE

        if (-not $Only) {
            Write-Host ""
            Write-Host "（数据库未停：需要时执行 .\scripts\db-stop.ps1）" -ForegroundColor DarkGray
        }
        exit $code
    }

    "restart" {
        $downParams = @{}
        if ($Only) { $downParams["Only"] = $Only }
        & (Join-Path $PSScriptRoot "stop-all.ps1") @downParams | Out-Null

        $upParams = @{}
        if ($Only) { $upParams["Only"] = $Only }
        if ($SkipHealthCheck) { $upParams["SkipHealthCheck"] = $true }

        try {
            & (Join-Path $PSScriptRoot "start-all.ps1") @upParams
        } catch {
            Write-Host "启动失败：$($_.Exception.Message)" -ForegroundColor Red
            exit 1
        }
        exit $LASTEXITCODE
    }
}