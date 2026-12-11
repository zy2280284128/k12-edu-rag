# 一键回归：单测 → 打包 → 重启五服务 → 冒烟断言 → （默认）停服
#
# 用途：每次改完代码跑这一条，绿了再提交/再进下一步。CI 上也跑同一条。
#   .\scripts\ci.ps1                # 跑完自动停服
#   .\scripts\ci.ps1 -KeepRunning   # 跑完保持运行，方便接着开浏览器验
#   .\scripts\ci.ps1 -SkipTests     # 只验部署（改脚本/改静态资源时用）
#   .\scripts\ci.ps1 -SkipLlm       # 跳过要调用大模型的用例（模型欠费/没网时用，会少验 SSE 与内部 RPC）
#   .\scripts\ci.ps1 -SkipRestart   # 不重启服务，直接对在跑的进程冒烟
param(
    [switch]$KeepRunning,
    [switch]$SkipTests,
    [switch]$SkipLlm,
    [switch]$SkipRestart
)

$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $PSScriptRoot
Set-Location $root

$steps = @()

function Step([string]$name, [scriptblock]$body) {
    $t0 = Get-Date
    Write-Host "`n=== $name ===" -ForegroundColor Cyan
    & $body
    if ($LASTEXITCODE -ne $null -and $LASTEXITCODE -ne 0) { throw "$name 失败（exit $LASTEXITCODE）" }
    $sec = [math]::Round(((Get-Date) - $t0).TotalSeconds, 1)
    Write-Host "  OK  $name  ${sec}s" -ForegroundColor Green
    $script:steps += [pscustomobject]@{ 步骤 = $name; 耗时 = "${sec}s"; 结果 = 'PASS' }
}

try {
    # 顺序很重要：先停服再打包。运行中的进程会占住 jar，
    # repackage 时 "Unable to rename ...jar to ...jar.original" 就是它导致的。
    if (-not $SkipRestart) {
        Step '停服（旧进程会占住 jar，必须先停）' { & "$PSScriptRoot\stop-all.ps1" | Out-Null }
    }

    if (-not $SkipTests) {
        Step '单元测试' { mvn -q test; if ($LASTEXITCODE -ne 0) { throw 'mvn test 失败' } }
    }
    Step '全量打包' { mvn -q package -DskipTests; if ($LASTEXITCODE -ne 0) { throw 'mvn package 失败' } }

    if (-not $SkipRestart) {
        Step '启动五服务' { & "$PSScriptRoot\start-all.ps1" | Out-Null }
    }
    Step '冒烟断言' {
        $smokeArgs = @{}
        if ($SkipLlm) { $smokeArgs['SkipLlm'] = $true }
        # 必须 *>&1：smoke-test 用 Write-Host 输出，属于信息流，只重定向 2>&1 会抓不到内容
        $out = & "$PSScriptRoot\smoke-test.ps1" @smokeArgs *>&1 | Out-String
        Write-Host $out.TrimEnd()
        if ($out -match 'FAIL') { throw '冒烟测试出现 FAIL' }
        if ($out -notmatch '0 失败') { throw '冒烟测试未给出「0 失败」结论' }
    }

    if (-not $KeepRunning) {
        Step '停服' { & "$PSScriptRoot\stop-all.ps1" | Out-Null }
    }

    Write-Host "`n=== 全部通过 ===" -ForegroundColor Green
    $steps | Format-Table -AutoSize
    exit 0
}
catch {
    Write-Host "`n=== 失败：$($_.Exception.Message) ===" -ForegroundColor Red
    if ($steps.Count -gt 0) { $steps | Format-Table -AutoSize }
    exit 1
}