# 评测守护脚本：跑评测 / 存基线 / 比对回退
#
# 用法：
#   .\scripts\eval-guard.ps1 -Run              # 触发一轮评测并等待结束，打印报告路径
#   .\scripts\eval-guard.ps1 -Run -SaveBaseline # 跑完并把这轮指标写进 eval\baseline.json
#   .\scripts\eval-guard.ps1                   # 用最新一份 JSON 报告与基线比对，掉点即报警
#   .\scripts\eval-guard.ps1 -Tolerance 0.05   # 放宽到 5 个点
#
# 退出码：0 = 未发现回退，1 = 有指标掉点或执行失败。可以直接挂进 ci.ps1。

param(
    [switch]$Run,
    [switch]$SaveBaseline,
    [double]$Tolerance = 0.03,
    [string]$EvalDir = 'D:\file\konwledge\eval'
)

$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $PSScriptRoot
$evalDir = $EvalDir
$baselineFile = Join-Path $evalDir 'baseline.json'
$evalBase = 'http://localhost:8083'

function Post-Eval([string]$path) {
    Invoke-WebRequest -Uri "$evalBase$path" -Method Post -UseBasicParsing -TimeoutSec 30 | Out-Null
}

if ($Run) {
    Write-Host '触发评测（四组消融）…' -ForegroundColor Cyan
    Post-Eval '/api/eval/run'
    $deadline = (Get-Date).AddMinutes(60)
    while ($true) {
        Start-Sleep -Seconds 5
        $s = Invoke-RestMethod "$evalBase/api/eval/status"
        Write-Host ("  状态 {0}  {1}/{2}" -f $s.status, $s.done, $s.total)
        if ($s.status -eq 'DONE') { Write-Host "  报告：$($s.reportPath)" -ForegroundColor Green; break }
        if ($s.status -eq 'FAILED') { throw "评测失败：$($s.error)" }
        if ((Get-Date) -gt $deadline) { throw '评测超时（60 分钟）' }
    }
}

# 找最新一份机器可读报告
$latest = Get-ChildItem $evalDir -Filter 'report-*.json' |
    Sort-Object LastWriteTime -Descending | Select-Object -First 1
if (-not $latest) { throw "没找到 report-*.json，先跑 .\scripts\eval-guard.ps1 -Run" }
$now = Get-Content $latest.FullName -Raw | ConvertFrom-Json
Write-Host "本轮报告：$($latest.Name)（生成于 $($now.generatedAt)）" -ForegroundColor Cyan

# 指标方向：越高越好 / 越低越好（幻觉率、时延）
$higherBetter = @('recall', 'correct', 'faithful', 'citationPrecision', 'noAnswer')
$lowerBetter = @('hallucinationRate')
$latency = @('p95', 'avgMs')

function Get-Map($report) {
    $m = @{}
    foreach ($v in $report.variants) { $m[$v.variant] = $v }
    return $m
}

if ($SaveBaseline) {
    Copy-Item $latest.FullName $baselineFile -Force
    Write-Host "基线已更新：$baselineFile" -ForegroundColor Green
    exit 0
}

if (-not (Test-Path $baselineFile)) {
    Write-Host "还没有基线：先跑 .\scripts\eval-guard.ps1 -Run -SaveBaseline" -ForegroundColor Yellow
    exit 0
}

$base = Get-Content $baselineFile -Raw | ConvertFrom-Json
$bm = Get-Map $base
$nm = Get-Map $now

$rows = @()
$regressions = @()
foreach ($variant in $nm.Keys) {
    if (-not $bm.ContainsKey($variant)) { continue }
    foreach ($k in ($higherBetter + $lowerBetter + $latency)) {
        $b = [double]$bm[$variant].$k
        $n = [double]$nm[$variant].$k
        if ($b -eq 0 -and $n -eq 0) { continue }
        $delta = $n - $b

        if ($latency -contains $k) {
            # 时延：涨 20% 以上（且超过 200ms）才算回退，避免抖动误报
            $regressed = ($b -gt 0) -and (($delta / $b) -gt 0.2) -and ($delta -gt 200)
            $better = ($b -gt 0) -and (($delta / $b) -lt -0.2)
        } elseif ($lowerBetter -contains $k) {
            $regressed = $delta -gt $Tolerance
            $better = $delta -lt (-1 * $Tolerance)
        } else {
            $regressed = $delta -lt (-1 * $Tolerance)
            $better = $delta -gt $Tolerance
        }

        $verdict = if ($regressed) { '回退' } elseif ($better) { '提升' } else { '持平' }
        $rows += [pscustomobject]@{
            组   = $variant
            指标 = $k
            基线 = [math]::Round($b, 3)
            本次 = [math]::Round($n, 3)
            差值 = [math]::Round($delta, 3)
            结论 = $verdict
        }
        if ($regressed) { $regressions += "$variant/$k：$([math]::Round($b,3)) → $([math]::Round($n,3))" }
    }
}

$rows | Sort-Object 组, 指标 | Format-Table -AutoSize

if ($regressions.Count -gt 0) {
    Write-Host "`n发现 $($regressions.Count) 处回退：" -ForegroundColor Red
    $regressions | ForEach-Object { Write-Host "  - $_" -ForegroundColor Red }
    exit 1
}
Write-Host "`n未发现回退（阈值 $Tolerance）" -ForegroundColor Green
exit 0