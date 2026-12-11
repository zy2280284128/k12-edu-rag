# =============================================================================
# 停止 ai-rag 全部微服务（Windows / PowerShell 7）
#
# 为什么是"逆序停"：
#   启动顺序是 knowledge -> chat -> eval -> gateway（被依赖的先起）。
#   停止反过来：先摘网关，外部请求立刻打不进来；再停 eval / chat，
#   最后停 knowledge。反过来的话，网关还在，上游已经没了，
#   停止过程中每个请求都会拿到 502，看起来像"服务挂了"。
#
# PID 从哪来（三级兜底，逐级降低可信度）：
#   1. logs/pids.json —— start-all.ps1 启动时记录，最准；
#   2. 端口监听者 —— PID 文件丢了、或服务是手工起的；
#   3. 进程命令行 —— 同名 jar 但端口没起来的残留进程，避免"看着停了其实还在跑"。
#   任何一级都只杀 java 进程：端口可能被别的程序抢走，误杀比停不掉更严重。
#
# 用法：
#   .\scripts\stop-all.ps1                    # 逆序停全部，并校验 4 个端口已释放
#   .\scripts\stop-all.ps1 -Only chat-service # 只停一个
#   .\scripts\stop-all.ps1 -SkipIde           # 保留 IDE 里正在调试的进程，只停 jar 起的
#   .\scripts\stop-all.ps1 -Force             # 端口被非 java 进程占用时也强行停（慎用）
#
# 关于 IDE 启动的进程：
#   从 IntelliJ 里 Run/Debug 起的服务，命令行里没有 -jar，而是 -classpath ...target\classes 加
#   idea_rt.jar / -agentlib:jdwp。它们同样占着端口，属于"正在跑的服务"，默认会被停掉；
#   但停掉等于掐断你的调试会话，所以额外标出类型，并给 -SkipIde 让你跳过。
#
# 退出码：0 = 全部停干净；1 = 有端口仍被占用
# =============================================================================

param(
    [switch]$Force,
    [switch]$SkipIde,
    [string[]]$Only = @()
)

$ErrorActionPreference = "Continue"
$ROOT = Split-Path -Parent $PSScriptRoot
$PID_FILE = Join-Path $ROOT "logs\pids.json"

# 启动顺序；停止时反转
$order = @(
    @{ name = "auth-service";      port = 8085; jar = "auth-service-1.0.0.jar" },
    @{ name = "knowledge-service"; port = 8081; jar = "knowledge-service-1.0.0.jar" },
    @{ name = "chat-service";      port = 8082; jar = "chat-service-1.0.0.jar" },
    @{ name = "customer-service";  port = 8084; jar = "customer-service-1.0.0.jar" },
    @{ name = "eval-service";      port = 8083; jar = "eval-service-1.0.0.jar" },
    @{ name = "api-gateway";       port = 8080; jar = "api-gateway-1.0.0.jar" }
)

function Test-Port([int]$p) {
    return $null -ne (Get-NetTCPConnection -LocalPort $p -State Listen -ErrorAction SilentlyContinue)
}

function Get-PortOwner([int]$p) {
    $conn = Get-NetTCPConnection -LocalPort $p -State Listen -ErrorAction SilentlyContinue | Select-Object -First 1
    if ($conn) { return [int]$conn.OwningProcess }
    return 0
}

function Test-IsJava([int]$procId) {
    $proc = Get-Process -Id $procId -ErrorAction SilentlyContinue
    return ($proc -and $proc.ProcessName -eq "java")
}

# 区分「jar 起的」和「IDE 调试起的」：命令行特征很稳定，比按进程名猜可靠
function Get-ProcKind([int]$procId) {
    $p = Get-CimInstance Win32_Process -Filter "ProcessId=$procId" -ErrorAction SilentlyContinue
    if (-not $p) { return "已退出" }
    if ($p.CommandLine -match 'idea_rt\.jar|spring-boot:run|-agentlib:jdwp') { return "IDE 调试" }
    if ($p.CommandLine -match '\s-jar\s') { return "jar" }
    return "java"
}

# ---------- 读 PID 文件 ----------
$pidMap = @{}
if (Test-Path -LiteralPath $PID_FILE) {
    try {
        foreach ($e in @(Get-Content -LiteralPath $PID_FILE -Raw | ConvertFrom-Json)) {
            if ($e -and $e.name) { $pidMap[$e.name] = [int]$e.pid }
        }
    } catch {
        Write-Warning "logs\pids.json 解析失败，改用端口查找：$($_.Exception.Message)"
    }
}

# ---------- 逆序停止 ----------
$results = @()
$skippedIde = @()   # 被 -SkipIde 跳过的服务：端口仍会被占用，但它不算失败

# 直接反转数组，比按名字排序可靠（名字排序会把 eval 排到最前，正好停错）
$reverse = $order.Clone()
[array]::Reverse($reverse)

foreach ($s in $reverse) {
    if ($Only.Count -gt 0 -and ($Only -notcontains $s.name)) { continue }

    $procId = 0
    $source = ""

    if ($pidMap.ContainsKey($s.name) -and (Test-IsJava $pidMap[$s.name])) {
        $procId = $pidMap[$s.name]
        $source = "pids.json"
    }

    if (-not $procId -and (Test-Port $s.port)) {
        $owner = Get-PortOwner $s.port
        if (Test-IsJava $owner) {
            $procId = $owner
            $source = "端口 $($s.port)"
        } elseif ($Force) {
            $procId = $owner
            $source = "端口 $($s.port)（非 java，-Force）"
        } else {
            Write-Warning "端口 $($s.port) 被非 java 进程占用（PID=$owner），跳过。确认要停就加 -Force"
        }
    }

    if (-not $procId) {
        # 端口没监听，但可能有上次没停干净的残留 java 进程
        $stale = Get-CimInstance Win32_Process -Filter "Name='java.exe'" -ErrorAction SilentlyContinue |
            Where-Object { $_.CommandLine -like "*$($s.jar)*" } | Select-Object -First 1
        if ($stale) {
            $procId = [int]$stale.ProcessId
            $source = "残留进程"
        }
    }

    if (-not $procId) {
        $results += [pscustomobject]@{ 服务 = $s.name; 端口 = $s.port; PID = "-"; 类型 = "-"; 结果 = "未运行" }
        continue
    }

    $kind = Get-ProcKind $procId

    if ($kind -eq "IDE 调试" -and $SkipIde) {
        Write-Host ("跳过 {0,-18} PID={1}  类型=IDE 调试（-SkipIde）" -f $s.name, $procId) -ForegroundColor DarkYellow
        $results += [pscustomobject]@{ 服务 = $s.name; 端口 = $s.port; PID = $procId; 类型 = $kind; 结果 = "跳过：IDE 调试中" }
        $skippedIde += $s.name
        continue
    }

    Write-Host ("停止 {0,-18} PID={1}  来源={2}  类型={3}" -f $s.name, $procId, $source, $kind)
    if ($kind -eq "IDE 调试") {
        Write-Host "       注意：这是 IDE 起的进程，停掉后 IDE 里会显示程序已退出" -ForegroundColor DarkYellow
    }
    Stop-Process -Id $procId -Force -ErrorAction SilentlyContinue

    # 等进程真的退出，再等端口释放：只 sleep 固定秒数容易在慢机器上误判
    $deadline = (Get-Date).AddSeconds(15)
    while ((Get-Date) -lt $deadline -and (Get-Process -Id $procId -ErrorAction SilentlyContinue)) {
        Start-Sleep -Milliseconds 300
    }

    $portFreed = $false
    $deadline = (Get-Date).AddSeconds(10)
    while ((Get-Date) -lt $deadline) {
        if (-not (Test-Port $s.port)) { $portFreed = $true; break }
        Start-Sleep -Milliseconds 300
    }

    $alive = $null -ne (Get-Process -Id $procId -ErrorAction SilentlyContinue)
    $result = if ($alive) { "失败：进程仍在" }
              elseif (-not $portFreed) { "失败：端口 $($s.port) 仍被占用" }
              else { "已停止" }

    $results += [pscustomobject]@{ 服务 = $s.name; 端口 = $s.port; PID = $procId; 类型 = $kind; 结果 = $result }
}

# ---------- 汇总 + 端口校验 ----------
Write-Host ""
$results | Format-Table -AutoSize

$stillListening = @()
foreach ($s in $order) {
    if ($Only.Count -gt 0 -and ($Only -notcontains $s.name)) { continue }
    if ($skippedIde -contains $s.name) { continue }
    if (Test-Port $s.port) { $stillListening += "$($s.name):$($s.port)" }
}

if ($stillListening.Count -eq 0) {
    if ($Only.Count -gt 0) {
        # 只停了其中几个：把它俩的 PID 记录删掉，其余服务的记录必须留着，
        # 否则下一次 stop-all.ps1 全靠端口兜底，眼看着文件里"什么都没记"会误判成已全停
        Write-Host ("端口校验：{0} 已释放" -f (($order | Where-Object { $Only -contains $_.name } | ForEach-Object { $_.port }) -join ' / ')) -ForegroundColor Green
        if (Test-Path $PID_FILE) {
            try {
                $keep = @(Get-Content -LiteralPath $PID_FILE -Raw | ConvertFrom-Json |
                    Where-Object { $Only -notcontains $_.name })
                if ($keep.Count -gt 0) {
                    ConvertTo-Json -InputObject @($keep) -Depth 3 | Set-Content -LiteralPath $PID_FILE -Encoding UTF8
                } else {
                    Remove-Item -LiteralPath $PID_FILE -Force -ErrorAction SilentlyContinue
                }
            } catch {
                Write-Warning "pids.json 更新失败（不影响本次停止）：$($_.Exception.Message)"
            }
        }
    } else {
        Write-Host "端口校验：8080 / 8081 / 8082 / 8083 / 8084 / 8085 均已释放" -ForegroundColor Green
        Remove-Item -LiteralPath $PID_FILE -Force -ErrorAction SilentlyContinue
    }
    if ($skippedIde.Count -gt 0) {
        Write-Host "保留（-SkipIde）：$($skippedIde -join ' / ')" -ForegroundColor DarkYellow
    }
    exit 0
} else {
    Write-Host "端口校验：仍在监听 -> $($stillListening -join ', ')" -ForegroundColor Red
    Write-Host "用 Get-NetTCPConnection -LocalPort <端口> 查占用者；必要时 stop-all.ps1 -Force" -ForegroundColor Yellow
    exit 1
}