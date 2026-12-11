# 鉴权链路联调：页面拦截 / 登录 / 权限点 / CSRF
$ErrorActionPreference = "Continue"
$base = "http://localhost:8080"

function Show($label, $value) { Write-Host ("{0,-34} {1}" -f $label, $value) }

# 不跟随跳转地探页面状态：PS7 的 -MaximumRedirection 0 会抛异常，改用 HttpClient
function Probe([string]$url, $session) {
    $handler = [System.Net.Http.HttpClientHandler]::new()
    $handler.AllowAutoRedirect = $false
    if ($session) { $handler.CookieContainer = $session.Cookies }
    $client = [System.Net.Http.HttpClient]::new($handler)
    $resp = $client.GetAsync($url).GetAwaiter().GetResult()
    $loc = if ($resp.Headers.Location) { $resp.Headers.Location.ToString() } else { "" }
    $client.Dispose()
    return [pscustomobject]@{ Status = [int]$resp.StatusCode; Location = $loc }
}

# 1) 未登录访问工作台 -> 应 302/303 到登录页
$r = Probe "$base/index.html"
Show "未登录 /index.html 状态" $r.Status
Show "  Location" $r.Location

# 2) 登录页可访问
$r = Invoke-WebRequest -Uri "$base/login.html" -UseBasicParsing -SkipHttpErrorCheck
Show "登录页状态" $r.StatusCode

# 3) 登录
$body = @{ username = "admin"; password = $env:SMOKE_PASS } | ConvertTo-Json
$login = Invoke-WebRequest -Uri "$base/api/auth/login" -Method Post -ContentType "application/json" -Body $body -SessionVariable s -UseBasicParsing -SkipHttpErrorCheck
Show "登录状态" $login.StatusCode

# 4) 我是谁
$me = Invoke-RestMethod -Uri "$base/api/auth/me" -WebSession $s
Show "me 用户" ($me.username + " / " + ($me.roles -join ","))
Show "me 权限数" $me.perms.Count

# 5) 登录后访问工作台
$r = Probe "$base/index.html" $s
Show "登录后 /index.html" $r.Status

# 6) 未登录调接口 -> 401
$r = Invoke-WebRequest -Uri "$base/api/chat/history" -UseBasicParsing -SkipHttpErrorCheck
Show "无 cookie 调 /api/chat/history" $r.StatusCode

# 7) 有 cookie 无 CSRF 的写请求 -> 403 CSRF_FAILED
$r = Invoke-WebRequest -Uri "$base/api/auth/logout" -Method Post -WebSession $s -UseBasicParsing -SkipHttpErrorCheck
Show "无 CSRF 头 POST logout" ($r.StatusCode.ToString() + " " + $r.Content)

# 8) 带 CSRF 头 -> 200
$csrf = ($s.Cookies.GetCookies("http://localhost:8080") | Where-Object { $_.Name -eq "airag_csrf" }).Value
$r = Invoke-WebRequest -Uri "$base/api/auth/logout" -Method Post -Headers @{ "X-CSRF-Token" = $csrf } -WebSession $s -UseBasicParsing -SkipHttpErrorCheck
Show "带 CSRF 头 POST logout" $r.StatusCode

# 9) 用 viewer 账号验证权限点
$login = Invoke-WebRequest -Uri "$base/api/auth/login" -Method Post -ContentType "application/json" -Body $body -SessionVariable s2 -UseBasicParsing -SkipHttpErrorCheck
$newUser = @{ username = "viewer1"; password = $env:SMOKE_VIEWER_PASS; displayName = "只读访客"; roleIds = @(3) } | ConvertTo-Json
$csrf = ($s2.Cookies.GetCookies("http://localhost:8080") | Where-Object { $_.Name -eq "airag_csrf" }).Value
$r = Invoke-WebRequest -Uri "$base/api/auth/admin/users" -Method Post -ContentType "application/json" -Body $newUser -Headers @{ "X-CSRF-Token" = $csrf } -WebSession $s2 -UseBasicParsing -SkipHttpErrorCheck
Show "建 viewer1(首次201/重跑409)" $r.StatusCode

$vb = @{ username = "viewer1"; password = $env:SMOKE_VIEWER_PASS } | ConvertTo-Json
$vl = Invoke-WebRequest -Uri "$base/api/auth/login" -Method Post -ContentType "application/json" -Body $vb -SessionVariable s3 -UseBasicParsing -SkipHttpErrorCheck
Show "viewer 登录" $vl.StatusCode
$vme = Invoke-RestMethod -Uri "$base/api/auth/me" -WebSession $s3
Show "viewer 权限" ($vme.perms -join ",")
$vcsrf = ($s3.Cookies.GetCookies("http://localhost:8080") | Where-Object { $_.Name -eq "airag_csrf" }).Value

$r = Invoke-WebRequest -Uri "$base/api/chat/cache/warm" -Method Post -ContentType "application/json" -Body "{}" -Headers @{ "X-CSRF-Token" = $vcsrf } -WebSession $s3 -UseBasicParsing -SkipHttpErrorCheck
Show "viewer 预热缓存(应403)" ($r.StatusCode.ToString() + " " + $r.Content)

# 10) 客服页：不允许匿名
$r = Probe "$base/cs.html"
Show "未登录 /cs.html" ($r.Status.ToString() + " " + $r.Location)
$r = Probe "$base/cs.html" $s3
Show "viewer 访问 /cs.html" $r.Status