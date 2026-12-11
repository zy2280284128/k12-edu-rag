# ============================================================
# 预热客服固定问题的答案缓存
#
# 用法：
#   .\scripts\warm-cs-cache.ps1            # 预热客服首屏那 8 条快捷问题
#   .\scripts\warm-cs-cache.ps1 -Wait      # 提交后前台等它跑完（默认直接返回）
#   .\scripts\warm-cs-cache.ps1 -Clear     # 先清空该分类的缓存再预热
#
# 为什么需要：本地推理机一题要 1~2 分钟，缓存不预热的话，
# 第一个点快捷问题的人要替所有人等。预热完命中是毫秒级。
# ============================================================
param(
    [string]$Base = "http://localhost:8080",
    [switch]$Wait,
    [switch]$Clear
)

$ErrorActionPreference = "Stop"
Write-Host "读取客服配置：$Base/api/cs/bootstrap" -ForegroundColor Cyan
$bs = Invoke-RestMethod -Uri "$Base/api/cs/bootstrap" -TimeoutSec 30
$qs = @($bs.hotQuestions | ForEach-Object { $_.text })
Write-Host ("分类 {0}（{1}），固定问题 {2} 条" -f $bs.categoryName, $bs.categoryId, $qs.Count)

if ($Clear) {
    $r = Invoke-RestMethod -Uri "$Base/api/chat/cache?categoryId=$($bs.categoryId)" -Method Delete -TimeoutSec 30
    Write-Host "已清空 $($r.removed) 条缓存" -ForegroundColor Yellow
}

$body = @{ categoryId = $bs.categoryId; questions = $qs } | ConvertTo-Json -Depth 5 -Compress
$resp = Invoke-RestMethod -Uri "$Base/api/chat/cache/warm" -Method Post `
    -ContentType "application/json" -Body ([Text.Encoding]::UTF8.GetBytes($body)) -TimeoutSec 60
Write-Host ("预热已提交：{0} 题，预计 {1} 分钟（每题约 90s，逐题串行）" -f $resp.count, [math]::Round($resp.count * 1.5))

if (-not $Wait) {
    Write-Host "不等了。进度：$Base/api/chat/cache/stats ，或 logs\chat-service.out.log 里的 'cache warm'" -ForegroundColor DarkGray
    return
}

$deadline = (Get-Date).AddMinutes($resp.count * 3 + 5)
while ((Get-Date) -lt $deadline) {
    Start-Sleep -Seconds 30
    $st = Invoke-RestMethod -Uri "$Base/api/chat/cache/stats" -TimeoutSec 30
    Write-Host ("[{0}] 已缓存 {1} 条 / 目标 {2} 条，累计命中 {3}" -f (Get-Date -Format "HH:mm:ss"), $st.entries, $resp.count, $st.hits)
    if ($st.entries -ge $resp.count) {
        Write-Host "预热完成：缓存里已有 $($st.entries) 条" -ForegroundColor Green
        return
    }
}
Write-Warning "等待超时，去 logs\chat-service.out.log 看 'cache warm failed' 记录"