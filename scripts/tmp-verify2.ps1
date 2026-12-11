$ErrorActionPreference = 'Stop'
$base = 'http://localhost:8080'
$log = @()

function Login($user, $pass) {
    $s = $null
    $body = @{ username = $user; password = $pass } | ConvertTo-Json
    $r = Invoke-WebRequest -Uri "$base/api/auth/login" -Method Post -Body $body -ContentType 'application/json' `
        -SessionVariable s -SkipHttpErrorCheck
    if ($r.StatusCode -ne 200) { throw "login $user -> $($r.StatusCode) $($r.Content)" }
    $csrf = ($s.Cookies.GetCookies($base) | Where-Object { $_.Name -eq 'airag_csrf' }).Value
    return @{ S = $s; H = @{ 'X-CSRF-Token' = $csrf } }
}

function Call($sess, $method, $path, $body, $expect) {
    $args = @{ Uri = "$base$path"; Method = $method; WebSession = $sess.S; Headers = $sess.H; SkipHttpErrorCheck = $true }
    if ($body -ne $null) {
        $args.Body = ($body | ConvertTo-Json -Depth 6)
        $args.ContentType = 'application/json'
    }
    $r = Invoke-WebRequest @args
    $tag = if ($r.StatusCode -eq $expect) { 'PASS' } else { 'FAIL' }
    $preview = ($r.Content -replace '\s+', ' ')
    if ($preview.Length -gt 220) { $preview = $preview.Substring(0, 220) + '...' }
    "$tag [$($r.StatusCode)] $method $path :: $preview"
}

$admin = Login 'admin' $env:SMOKE_PASS

Call $admin 'GET'  '/api/chat/runtime' $null 200
Call $admin 'POST' '/api/chat/feedback' @{ conversationId = 'verify-conv-1'; question = '课程能退费吗'; answer = '开课前7天可全额退款'; vote = 'DOWN'; comment = '自动化验证' } 200
Call $admin 'GET'  '/api/chat/feedback/stats?days=30' $null 200
Call $admin 'GET'  '/api/cs/tickets/all?page=1&size=3' $null 200
Call $admin 'GET'  '/api/cs/stats' $null 200
Call $admin 'GET'  '/api/cs/quality?days=7' $null 200
Call $admin 'GET'  '/api/auth/admin/audit?page=1&size=3&keyword=admin' $null 200
Call $admin 'GET'  '/api/auth/admin/login-logs?page=1&size=2&result=success' $null 200
$r = Invoke-WebRequest -Uri "$base/api/auth/admin/audit/export?type=audit" -WebSession $admin.S -SkipHttpErrorCheck
"$(if ($r.StatusCode -eq 200) {'PASS'} else {'FAIL'}) [$($r.StatusCode)] GET /api/auth/admin/audit/export :: bytes=$($r.RawContentLength) type=$($r.Headers.'Content-Type')"
Call $admin 'GET'  '/api/kb/documents' $null 200
Call $admin 'POST' '/api/chat/verify' @{ answer = '整机保修期是一年。'; citations = @(@{ source = 'x.md'; text = '整机保修期为一年' }) } 200

# 单篇文档详情：先取文档名
$docs = (Invoke-WebRequest -Uri "$base/api/kb/documents" -WebSession $admin.S).Content | ConvertFrom-Json
$firstName = ($docs.PSObject.Properties.Name | Select-Object -First 1)
Call $admin 'GET' "/api/kb/documents/$([uri]::EscapeDataString($firstName))" $null 200

# BM25 权重
Call $admin 'POST' '/api/kb/bm25-weight?w=0.3' $null 200
Call $admin 'POST' '/api/chat/history' $null 405 -ErrorAction SilentlyContinue
$hh = Invoke-WebRequest -Uri "$base/api/chat/history?conversationId=verify-conv-1" -Method Delete -WebSession $admin.S -Headers $admin.H -SkipHttpErrorCheck
"$(if ($hh.StatusCode -eq 200) {'PASS'} else {'FAIL'}) [$($hh.StatusCode)] DELETE /api/chat/history :: $($hh.Content)"

# 改密：错误旧密码必须 400，不能真的改掉
$pw = Invoke-WebRequest -Uri "$base/api/auth/password" -Method Post -Body (@{ oldPassword = 'wrong-pass'; newPassword = 'Admin-N3w-Pass' } | ConvertTo-Json) `
    -ContentType 'application/json' -WebSession $admin.S -Headers $admin.H -SkipHttpErrorCheck
"$(if ($pw.StatusCode -eq 400 -or $pw.StatusCode -eq 401) {'PASS'} else {'FAIL'}) [$($pw.StatusCode)] POST /api/auth/password(错误旧密码) :: $(($pw.Content -replace '\s+',' '))"

# 页面可达性：admin 进坐席台，viewer1 应被挡
function PageStatus($sess, $path) {
    $h = [System.Net.Http.HttpClientHandler]::new()
    $h.AllowAutoRedirect = $false
    $h.CookieContainer = $sess.S.Cookies
    $c = [System.Net.Http.HttpClient]::new($h)
    $resp = $c.GetAsync("$base$path").Result
    $code = [int]$resp.StatusCode
    $loc = if ($resp.Headers.Location) { $resp.Headers.Location.ToString() } else { '' }
    $c.Dispose()
    return @{ Code = $code; Loc = $loc }
}
$p1 = PageStatus $admin '/cs-agent.html'
"$(if ($p1.Code -eq 200) {'PASS'} else {'FAIL'}) [$($p1.Code)] GET /cs-agent.html (admin) -> $($p1.Loc)"

$viewer = Login 'viewer1' $env:SMOKE_VIEWER_PASS
$p2 = PageStatus $viewer '/cs-agent.html'
"$(if ($p2.Code -eq 303 -and $p2.Loc -ne '/cs-agent.html') {'PASS'} else {'FAIL'}) [$($p2.Code)] GET /cs-agent.html (viewer1) -> $($p2.Loc)"
Call $viewer 'GET' '/api/cs/tickets/all?page=1&size=3' $null 403