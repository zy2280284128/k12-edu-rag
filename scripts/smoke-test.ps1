# ai-rag 冒烟测试（替代手工逐条 curl）
#
# 用法：
#   .\scripts\smoke-test.ps1                    # 打网关 8080
#   .\scripts\smoke-test.ps1 -Base http://localhost:8080
#   .\scripts\smoke-test.ps1 -SkipLlm           # 不跑会调用模型/耗时的用例
#
# 退出码：0 = 全部通过，1 = 有失败项（可直接接 CI）

param(
    [string]$Base = "http://localhost:8080",
    [string]$ChatBase = "http://localhost:8082",
    [string]$KnowledgeBase = "http://localhost:8081",
    [switch]$SkipLlm,
    # 鉴权上线后所有接口都要登录态；默认从 config/secrets.env 的 SMOKE_USER / SMOKE_PASS 读
    [string]$AuthUser = "",
    [string]$AuthPass = ""
)

$ErrorActionPreference = "Continue"
$passCount = 0
$fail = 0
$results = @()

# ---------- 0. 登录：拿会话 Cookie 与 CSRF 令牌 ----------
# 用 $PSDefaultParameterValues 统一注入，避免给 19 条用例逐个加 -WebSession
if (-not $AuthUser -or -not $AuthPass) {
    $secrets = Join-Path (Split-Path -Parent $PSScriptRoot) "config\secrets.env"
    if (Test-Path $secrets) {
        foreach ($line in Get-Content -LiteralPath $secrets) {
            $t = $line.Trim()
            if ($t -eq "" -or $t.StartsWith("#")) { continue }
            $i = $t.IndexOf("=")
            if ($i -le 0) { continue }
            $k = $t.Substring(0, $i).Trim()
            $v = $t.Substring($i + 1).Trim()
            if ($k -eq "SMOKE_USER" -and -not $AuthUser) { $AuthUser = $v }
            if ($k -eq "SMOKE_PASS" -and -not $AuthPass) { $AuthPass = $v }
        }
    }
}
if (-not $AuthUser -or -not $AuthPass) {
    throw "缺少冒烟账号：请在 config/secrets.env 里配置 SMOKE_USER / SMOKE_PASS，或传 -User <账号> -Pass <密码>"
}

try {
    $login = Invoke-WebRequest -Uri "$Base/api/auth/login" -Method Post -ContentType "application/json" `
        -Body ([Text.Encoding]::UTF8.GetBytes((@{ username = $AuthUser; password = $AuthPass } | ConvertTo-Json))) `
        -SessionVariable sess -UseBasicParsing -SkipHttpErrorCheck -TimeoutSec 15
} catch {
    throw "登录请求失败（网关或 auth-service 未就绪？）：$($_.Exception.Message)"
}
if ($login.StatusCode -ne 200) { throw "冒烟账号登录失败：HTTP $($login.StatusCode)（$AuthUser）$($login.Content)" }

$csrf = ($sess.Cookies.GetCookies($Base) | Where-Object { $_.Name -eq "airag_csrf" }).Value
# 整体赋值（而不是逐项 $PSDefaultParameterValues[...] = ...），否则会改到调用方的同名变量、影响同进程随后跑的脚本
$PSDefaultParameterValues = @{
    'Invoke-WebRequest:WebSession' = $sess
    'Invoke-WebRequest:Headers'    = @{ 'X-CSRF-Token' = $csrf }
}

function Check([string]$name, [scriptblock]$body) {
    try {
        $detail = & $body
        Write-Host ("  PASS  {0}" -f $name) -ForegroundColor Green
        if ($detail) { Write-Host ("        {0}" -f $detail) -ForegroundColor DarkGray }
        $script:passCount++
        $script:results += [pscustomobject]@{ name = $name; ok = $true; detail = "$detail" }
    } catch {
        Write-Host ("  FAIL  {0} -> {1}" -f $name, $_.Exception.Message) -ForegroundColor Red
        $script:fail++
        $script:results += [pscustomobject]@{ name = $name; ok = $false; detail = $_.Exception.Message }
    }
}

function Get-Json([string]$path) {
    $r = Invoke-WebRequest -Uri "$Base$path" -TimeoutSec 15 -UseBasicParsing
    if ($r.StatusCode -ne 200) { throw "HTTP $($r.StatusCode)" }
    return $r.Content | ConvertFrom-Json
}

function Post-Json([string]$path, $bodyObj) {
    $json = $bodyObj | ConvertTo-Json -Depth 6 -Compress
    $r = Invoke-WebRequest -Uri "$Base$path" -Method POST -ContentType "application/json" `
        -Body ([Text.Encoding]::UTF8.GetBytes($json)) -TimeoutSec 30 -UseBasicParsing
    if ($r.StatusCode -ne 200) { throw "HTTP $($r.StatusCode)" }
    return $r.Content | ConvertFrom-Json
}

Write-Host "`n=== ai-rag 冒烟测试 @ $Base ===`n" -ForegroundColor Cyan

# ---------- 1. 网关与静态页 ----------
Write-Host "[网关]" -ForegroundColor Yellow
Check "GET / 返回页面" {
    $r = Invoke-WebRequest -Uri "$Base/" -TimeoutSec 10 -UseBasicParsing
    if ($r.StatusCode -ne 200) { throw "HTTP $($r.StatusCode)" }
    if ($r.Content.Length -lt 2000) { throw "页面内容疑似不完整（$($r.Content.Length) 字节）" }
    "$($r.Content.Length) 字节"
}

Check "GET /不存在的路径 应 404 且是统一错误 JSON" {
    try {
        Invoke-WebRequest -Uri "$Base/nope-smoke" -TimeoutSec 10 -UseBasicParsing | Out-Null
        throw "期望 404，实际 200"
    } catch {
        $code = [int]$_.Exception.Response.StatusCode
        if ($code -ne 404) { throw "期望 404，实际 $code" }
        if ($_.ErrorDetails.Message -notmatch '"code"') { throw "404 响应体不是统一结构" }
        "404 + 统一错误体"
    }
}

# ---------- 2. knowledge-service ----------
Write-Host "`n[knowledge-service]" -ForegroundColor Yellow
Check "GET /api/kb/stats 有切片" {
    $s = Get-Json "/api/kb/stats"
    if (-not $s.totalChunks -or $s.totalChunks -le 0) { throw "totalChunks=$($s.totalChunks)，知识库为空" }
    "totalChunks=$($s.totalChunks)"
}

Check "GET /api/kb/documents 有文档" {
    $d = Get-Json "/api/kb/documents"
    $n = ($d.PSObject.Properties | Measure-Object).Count
    if ($n -eq 0) { throw "文档清单为空" }
    "$n 篇"
}

Check "GET /api/kb/debug/retrieve 三路召回都有结果" {
    # 注意：这个接口是 GET + query 参数（q），不是 POST（POST 会 405）
    $r = Get-Json "/api/kb/debug/retrieve?q=$([uri]::EscapeDataString('保修期多久'))"
    if (-not $r.vector -or $r.vector.Count -eq 0) { throw "向量召回为空" }
    if (-not $r.fused -or $r.fused.Count -eq 0) { throw "融合结果为空" }
    if ($null -eq $r.bm25) { throw "bm25 字段缺失" }
    "vector=$($r.vector.Count) bm25=$($r.bm25.Count) fused=$($r.fused.Count)"
}

Check "GET /api/kb/debug/retrieve 用 POST 调应 405（不是 500）" {
    try {
        Invoke-WebRequest -Uri "$KnowledgeBase/api/kb/debug/retrieve" -Method POST `
            -ContentType "application/json" -Body '{}' -TimeoutSec 10 -UseBasicParsing | Out-Null
        throw "期望 405，实际 200"
    } catch {
        $code = [int]$_.Exception.Response.StatusCode
        if ($code -ne 405) { throw "期望 405，实际 $code（框架 4xx 被吞成 5xx 是这次的回归点）" }
        "405 已保留"
    }
}

Check "POST /internal/retrieve 空 query 应 400（入参校验）" {
    try {
        Invoke-WebRequest -Uri "$KnowledgeBase/internal/retrieve" -Method POST `
            -ContentType "application/json" -Body '{"query":"","topK":5}' -TimeoutSec 10 -UseBasicParsing | Out-Null
        throw "期望 400，实际 200"
    } catch {
        $code = [int]$_.Exception.Response.StatusCode
        if ($code -ne 400) { throw "期望 400，实际 $code" }
        "400 已拦截"
    }
}

# ---------- 3. chat-service ----------
Write-Host "`n[chat-service]" -ForegroundColor Yellow
Check "GET /api/prompt/list 读到提示词" {
    $p = Get-Json "/api/prompt/list"
    if ($p.Count -eq 0) { throw "提示词目录为空" }
    "$($p.Count) 个"
}

Check "GET /api/chat/history 空会话返回空数组（不是 500）" {
    $h = Get-Json "/api/chat/history?conversationId=smoke-$([guid]::NewGuid().ToString('N').Substring(0,6))"
    if ($null -ne $h -and $h.Count -gt 0) { throw "新会话却查到了历史" }
    "ok"
}

Check "POST /api/chat/verify 逐句判定可用（不依赖模型）" {
    # 构造一个"1 句正确引用 + 1 句编造引用"的答案，验证四类判定至少能跑通
    $payload = @{
        answer    = "整机保修期为 12 个月[1]。屏幕碎裂不在保修范围内[4]。"
        citations = @(@{ source = "产品手册.md"; text = "整机保修期为 12 个月，自签收之日起计算。" })
    } | ConvertTo-Json -Depth 5 -Compress
    $r = Invoke-WebRequest -Uri "$ChatBase/api/chat/verify" -Method POST -ContentType "application/json; charset=utf-8" `
        -Body ([Text.Encoding]::UTF8.GetBytes($payload)) -TimeoutSec 30 -UseBasicParsing
    $v = $r.Content | ConvertFrom-Json
    if ($v.sentences -le 0) { throw "sentences=0，校验没拿到正文" }
    if ($v.supported -lt 1) { throw "正确引用没有被判 supported" }
    if (-not ($v.fabricatedCites -contains 4)) { throw "越界编号 [4] 没被记入 fabricatedCites" }
    "判定 $($v.sentences) 句 / supported=$($v.supported) / fabricated=[$($v.fabricatedCites -join ',')]"
}

Check "POST /api/chat/stream 库外问题毫秒级拒答（不调模型）" {
    # 知识库里没有"股票代码"这种东西：应命中相似度阈值直接拒答，
    # 事件链只走 citations(空) → token(拒答话术) → verify(refusal=1) → done。
    # 若这里跑了几十秒，说明 CHAT_MIN_SIMILARITY 没配，仍把问题丢给了模型。
    $bs = Get-Json "/api/cs/bootstrap"
    $payload = @{ question = "你们公司股票代码是多少"; conversationId = "smoke-oos"; categoryId = $bs.categoryId } | ConvertTo-Json -Compress
    $sw = [Diagnostics.Stopwatch]::StartNew()
    $r = Invoke-WebRequest -Uri "$Base/api/chat/stream" -Method POST -ContentType "application/json" `
        -Body ([Text.Encoding]::UTF8.GetBytes($payload)) -TimeoutSec 45 -UseBasicParsing
    $sw.Stop()
    $text = $r.Content
    if ($text -match "event:error") { throw "流里出现 error 事件" }
    $vm = [regex]::Match($text, "event:verify[\r\n]+data:(?<j>.+)")
    if (-not $vm.Success) { throw "缺少 verify 事件" }
    $v = $vm.Groups['j'].Value.Trim() | ConvertFrom-Json
    if ($v.refusal -lt 1) { throw "refusal=$($v.refusal)：库外问题没被判成拒答（查 CHAT_MIN_SIMILARITY / CHAT_MIN_BM25）" }
    "耗时 $([math]::Round($sw.Elapsed.TotalSeconds,1))s / refusal=1"
}

Check "GET /api/chat/cache/stats 答案缓存可查" {
    $s = Get-Json "/api/chat/cache/stats"
    if ($null -eq $s.entries) { throw "统计里没有 entries：缓存表可能没建（sql/chat-schema.sql）" }
    "enabled=$($s.enabled) / $($s.entries) 条 / 命中 $($s.hits) 次"
}

if (-not $SkipLlm) {
    Check "POST /api/chat/stream 有 citations / token / done / verify 事件" {
        $body = @{ question = "保修期多久"; conversationId = "smoke-stream" } | ConvertTo-Json -Compress
        $r = Invoke-WebRequest -Uri "$Base/api/chat/stream" -Method POST -ContentType "application/json" `
            -Body ([Text.Encoding]::UTF8.GetBytes($body)) -TimeoutSec 240 -UseBasicParsing
        $text = $r.Content
        # 事件名以 ChatController 为准：citations → token(多次) → done；出错才是 error
        if ($text -notmatch "event:citations") { throw "缺少 citations 事件" }
        if ($text -notmatch "event:token") { throw "缺少 token 事件" }
        if ($text -notmatch "event:done") { throw "流没有正常结束（缺 done），可能中断" }
        if ($text -match "event:error") { throw "流里出现 error 事件" }
        $tokens = ([regex]::Matches($text, "event:token")).Count
        # 引用校验回归：事件必须在，且判定句数大于 0。
        # 历史踩坑：verify 若不用 Flux.defer 包住，订阅时正文还是空的，永远 sentences=0。
        if ($text -notmatch "event:verify") { throw "缺少 verify 事件（引用校验没跑）" }
        $vm = [regex]::Match($text, "event:verify[\r\n]+data:(?<j>.+)")
        if (-not $vm.Success) { throw "verify 事件没有 data 正文" }
        $v = $vm.Groups['j'].Value.Trim() | ConvertFrom-Json
        if ($v.sentences -le 0) { throw "verify.sentences=0，校验没拿到正文（检查 Flux.defer）" }
        "token 事件 $tokens 次 / verify 判定 $($v.sentences) 句、幻觉率 $($v.hallucinationRate)"
    }

    Check "POST /internal/ask 同步问答可用（eval 判卷依赖）" {
        # 内部 RPC 只在 chat-service 上，网关不转发 /internal/**
        $json = @{ question = "保修期多久" } | ConvertTo-Json -Compress
        $r = Invoke-WebRequest -Uri "$ChatBase/internal/ask" -Method POST -ContentType "application/json" `
            -Body ([Text.Encoding]::UTF8.GetBytes($json)) -TimeoutSec 300 -UseBasicParsing
        if ($r.StatusCode -ne 200) { throw "HTTP $($r.StatusCode)" }
        $a = $r.Content | ConvertFrom-Json
        if (-not $a.answer) { throw "answer 为空" }
        if ($null -eq $a.citations) { throw "citations 字段缺失" }
        "answer $($a.answer.Length) 字 / citations $($a.citations.Count) 条"
    }
}

# ---------- 4. customer-service ----------
Write-Host "`n[customer-service]" -ForegroundColor Yellow
Check "GET /api/cs/bootstrap 返回快捷问题与客服语料分类" {
    $b = Get-Json "/api/cs/bootstrap"
    $chips = if ($b.welcomeChips) { $b.welcomeChips.Count } else { 0 }
    $svc = if ($b.services) { $b.services.Count } else { 0 }
    if ($chips -lt 4 -and $svc -lt 4) { throw "快捷问题不足（chips=$chips services=$svc）" }
    if (-not $b.categoryId) { throw "categoryId 为空：知识库里找不到「客服语料」分类" }
    if (-not $b.welcome -or $b.welcome.Count -eq 0) { throw "欢迎语为空" }
    "$($b.brand) / chips $chips 条 / services $svc 条 / 分类 $($b.categoryName)=$($b.categoryId) / 在线=$($b.online)"
}

Check "POST /api/cs/transfer 生成工单号" {
    $conv = "smoke-cs-$([guid]::NewGuid().ToString('N').Substring(0,6))"
    $t = Post-Json "/api/cs/transfer" @{
        conversationId = $conv
        topic          = "课程咨询"
        phone          = "13800000000"
        detail         = "想了解秋季班课程安排和优惠，顺便问下退费规则"
    }
    # 前缀来自 customer-service 的 app.cs.ticket-prefix（现为 QH），这里只校验"2 位大写字母 + 14 位数字"
    if (-not $t.ticketNo -or $t.ticketNo -notmatch '^[A-Z]{2}\d{14}$') { throw "工单号格式不对：$($t.ticketNo)" }
    if (-not $t.queueNo) { throw "缺少排队号" }
    $script:smokeConv = $conv
    "工单 $($t.ticketNo) / 排队 $($t.queueNo) / 状态 $($t.status)"
}

Check "GET /api/cs/tickets 能查回刚建的工单" {
    $r = Get-Json "/api/cs/tickets?conversationId=$($script:smokeConv)"
    if ($r.count -lt 1) { throw "查不到工单（count=$($r.count)）" }
    "count=$($r.count) 最早=$($r.tickets[0].ticketNo)"
}

Check "POST /api/cs/transfer 描述过短应 400（入参校验）" {
    try {
        Invoke-WebRequest -Uri "$Base/api/cs/transfer" -Method POST -ContentType "application/json" `
            -Body ([Text.Encoding]::UTF8.GetBytes('{"conversationId":"x","detail":"坏"}')) `
            -TimeoutSec 10 -UseBasicParsing | Out-Null
        throw "期望 400，实际 200"
    } catch {
        $code = [int]$_.Exception.Response.StatusCode
        if ($code -ne 400) { throw "期望 400，实际 $code" }
        "400 已拦截"
    }
}

Check "POST /api/cs/feedback 6 分应 400、5 分应成功" {
    try {
        Invoke-WebRequest -Uri "$Base/api/cs/feedback" -Method POST -ContentType "application/json" `
            -Body ([Text.Encoding]::UTF8.GetBytes('{"conversationId":"x","score":6}')) `
            -TimeoutSec 10 -UseBasicParsing | Out-Null
        throw "期望 400，实际 200"
    } catch {
        $code = [int]$_.Exception.Response.StatusCode
        if ($code -ne 400) { throw "6 分期望 400，实际 $code" }
    }
    $f = Post-Json "/api/cs/feedback" @{ conversationId = $script:smokeConv; score = 5; tags = @("解决快") }
    if (-not $f.ok) { throw "5 分评价没有成功" }
    "6 分被拦 / 5 分通过，均值 $($f.avgScore)"
}

Check "GET /api/cs/stats 统计可用" {
    $s = Get-Json "/api/cs/stats"
    if ($null -eq $s.totalTickets) { throw "totalTickets 缺失" }
    "工单 $($s.totalTickets) 条 / 评价 $($s.feedbackCount) 条 / 均值 $($s.avgScore)"
}

# ---------- 5. eval-service ----------
Write-Host "`n[eval-service]" -ForegroundColor Yellow
Check "GET /api/eval/status 可用" {
    $s = Get-Json "/api/eval/status"
    if (-not $s.status) { throw "status 字段缺失" }
    "status=$($s.status)"
}

# ---------- 总结 ----------
$total = $passCount + $fail
Write-Host "`n=== 结果：$passCount/$total 通过，$fail 失败 ===" -ForegroundColor $(if ($fail -eq 0) { "Green" } else { "Red" })
if ($fail -gt 0) {
    Write-Host "失败项：" -ForegroundColor Red
    $results | Where-Object { -not $_.ok } | ForEach-Object { Write-Host "  - $($_.name): $($_.detail)" -ForegroundColor Red }
    exit 1
}
exit 0