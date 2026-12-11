# SkyWalking（OAP + UI）停止脚本
# 用法：
#   .\scripts\sw-stop.ps1          # 停 UI + OAP
#   .\scripts\sw-stop.ps1 -OnlyUi  # 只停 UI

param(
    [switch]$OnlyUi
)

$ErrorActionPreference = "Stop"
$ROOT = Split-Path -Parent $PSScriptRoot
$PID_FILE = Join-Path $ROOT "logs\sw-pids.json"

$targets = if ($OnlyUi) { @("ui") } else { @("ui", "oap") }

$pids = @()
if (Test-Path $PID_FILE) {
    $pids = @(Get-Content -LiteralPath $PID_FILE -Raw | ConvertFrom-Json)
}

foreach ($name in $targets) {
    $entry = $pids | Where-Object { $_.name -eq $name } | Select-Object -First 1
    if (-not $entry) { continue }
    $proc = Get-Process -Id $entry.pid -ErrorAction SilentlyContinue
    if ($proc) {
        Stop-Process -Id $entry.pid -Force
        Write-Host ("已停止 {0,-4} PID={1}" -f $name, $entry.pid)
    }
}

# 兜底：PID 文件丢了/进程号被复用，按端口收尾
if (-not $OnlyUi) {
    foreach ($port in 11800, 12800) {
        $conn = Get-NetTCPConnection -LocalPort $port -State Listen -ErrorAction SilentlyContinue | Select-Object -First 1
        if ($conn) {
            Stop-Process -Id $conn.OwningProcess -Force -ErrorAction SilentlyContinue
            Write-Host "已释放端口 $port（PID=$($conn.OwningProcess)）"
        }
    }
}

if (Test-Path $PID_FILE) {
    $left = @($pids | Where-Object { $_.name -notin $targets })
    @($left) | ConvertTo-Json -Depth 3 | Set-Content -LiteralPath $PID_FILE -Encoding UTF8
}

Write-Host "SkyWalking 已停止" -ForegroundColor DarkGray