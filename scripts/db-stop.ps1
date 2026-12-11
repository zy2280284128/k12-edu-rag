# =============================================================================
# PostgreSQL 停止脚本（Windows / PowerShell 7）
#
# 优先 pg_ctl stop -m fast（干净关库，不打断正在提交的事务）；
# 没有 pg_ctl 或启动方式是服务时，退化为 Stop-Service。
#
# 用法：
#   .\scripts\db-stop.ps1
#   .\scripts\db-stop.ps1 -PgBin "D:\Program Files\PostgreSQL\19\bin" -DataDir "...\data"
#   .\scripts\db-stop.ps1 -Force     # 立即关闭（-m immediate），仅在上两步都卡住时用
# =============================================================================

param(
    [string]$PgBin = "",
    [string]$DataDir = "",
    [int]$Port = 5432,
    [switch]$Force
)

$ErrorActionPreference = "Continue"

function Info($m) { Write-Host "  $m" }
function Ok($m)   { Write-Host "  $m" -ForegroundColor Green }
function Warn($m) { Write-Host "  $m" -ForegroundColor Yellow }
function Bad($m)  { Write-Host "  $m" -ForegroundColor Red }

$IsAdmin = (New-Object Security.Principal.WindowsPrincipal(
        [Security.Principal.WindowsIdentity]::GetCurrent())
    ).IsInRole([Security.Principal.WindowsBuiltInRole]::Administrator)

Write-Host "`n=== PostgreSQL 停止 (port=$Port) ===`n" -ForegroundColor Cyan

$listening = Get-NetTCPConnection -LocalPort $Port -State Listen -ErrorAction SilentlyContinue
if (-not $listening) {
    Ok "127.0.0.1:$Port 没有监听，数据库本来就没在跑。"
    exit 0
}

# ---------- 定位安装 ----------
$target = $null
if ($PgBin) {
    if (-not $DataDir) { $DataDir = Join-Path (Split-Path -Parent $PgBin) "data" }
    $target = [pscustomobject]@{ Bin = $PgBin; Data = $DataDir }
} else {
    foreach ($base in @("D:\Program Files\PostgreSQL", "C:\Program Files\PostgreSQL")) {
        if (-not (Test-Path $base)) { continue }
        foreach ($v in (Get-ChildItem $base -Directory -ErrorAction SilentlyContinue | Sort-Object Name -Descending)) {
            $bin = Join-Path $v.FullName "bin"
            $data = Join-Path $v.FullName "data"
            if ((Test-Path (Join-Path $bin "pg_ctl.exe")) -and (Test-Path (Join-Path $data "PG_VERSION"))) {
                $target = [pscustomobject]@{ Bin = $bin; Data = $data }
                break
            }
        }
        if ($target) { break }
    }
}

$mode = if ($Force) { "immediate" } else { "fast" }

# ---------- 1) 先试 pg_ctl（只有非管理员能操作自己拉起的实例）----------
if ($target -and (Test-Path (Join-Path $target.Bin "pg_ctl.exe"))) {
    if ($IsAdmin) {
        Warn "当前是管理员；若实例是服务方式启动的，请走服务停止（脚本会自动尝试）。"
    } else {
        Info "pg_ctl stop -m $mode -D `"$($target.Data)`""
        & (Join-Path $target.Bin "pg_ctl.exe") stop -D $target.Data -m $mode -w -t 60 *> $null
        if ($LASTEXITCODE -eq 0) {
            Ok "已通过 pg_ctl 停止。"
            exit 0
        }
        Warn "pg_ctl 停止失败（可能实例是以服务方式运行的），继续尝试服务。"
    }
}

# ---------- 2) 服务方式 ----------
$svc = Get-CimInstance Win32_Service -Filter "Name LIKE 'postgresql%'" -ErrorAction SilentlyContinue |
    Where-Object { $_.State -eq "Running" } | Select-Object -First 1

if ($svc) {
    if (-not $IsAdmin) {
        Bad "数据库以服务 $($svc.Name) 运行，停止服务需要管理员权限。"
        Write-Host "  用管理员 PowerShell 执行：Stop-Service $($svc.Name)" -ForegroundColor Yellow
        exit 1
    }
    Info "停止服务：$($svc.Name)"
    Stop-Service -Name $svc.Name -Force -ErrorAction SilentlyContinue
    Start-Sleep -Seconds 2
    if (-not (Get-NetTCPConnection -LocalPort $Port -State Listen -ErrorAction SilentlyContinue)) {
        Ok "已停止服务 $($svc.Name)。"
        exit 0
    }
    Bad "服务已发停止指令，但 $Port 仍在监听。"
    exit 1
}

# ---------- 3) 兜底：没有 pg_ctl 也没有服务，只能按进程停 ----------
$pid5432 = ($listening | Select-Object -First 1).OwningProcess
$proc = Get-Process -Id $pid5432 -ErrorAction SilentlyContinue
if ($proc -and $proc.ProcessName -eq "postgres") {
    Warn "找不到 pg_ctl 与服务，按进程强制结束 postgres PID=$pid5432（可能遗留 WAL，下次启动会自动恢复）。"
    if (-not $IsAdmin -and $proc.SessionId -ne (Get-Process -Id $PID).SessionId) {
        Bad "该进程属于其他会话，需要管理员权限结束。"
        exit 1
    }
    Stop-Process -Id $pid5432 -Force -ErrorAction SilentlyContinue
    Start-Sleep -Seconds 2
    if (-not (Get-NetTCPConnection -LocalPort $Port -State Listen -ErrorAction SilentlyContinue)) {
        Ok "已停止。"
        exit 0
    }
}

Bad "未能停止 $Port 上的数据库实例，请手工检查。"
exit 1