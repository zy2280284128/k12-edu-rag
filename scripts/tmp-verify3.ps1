$ErrorActionPreference = 'Stop'
$base = 'http://localhost:8080'

function Login($user, $pass) {
    $s = $null
    $r = Invoke-WebRequest -Uri "$base/api/auth/login" -Method Post -Body (@{username=$user;password=$pass} | ConvertTo-Json) -ContentType 'application/json' -SessionVariable s -SkipHttpErrorCheck
    if ($r.StatusCode -ne 200) { throw "login $user failed" }
    $csrf = ($s.Cookies.GetCookies($base) | Where-Object { $_.Name -eq 'airag_csrf' }).Value
    return @{ S = $s; H = @{ 'X-CSRF-Token' = $csrf } }
}
function Send($sess, $method, $path, $body) {
    $a = @{ Uri = "$base$path"; Method = $method; WebSession = $sess.S; Headers = $sess.H; SkipHttpErrorCheck = $true }
    if ($body -ne $null) { $a.Body = ($body | ConvertTo-Json -Depth 6); $a.ContentType = 'application/json' }
    $r = Invoke-WebRequest @a
    return @{ Code = $r.StatusCode; Text = ($r.Content -replace '\s+',' ') }
}
function Page($sess, $path) {
    $h = [System.Net.Http.HttpClientHandler]::new(); $h.AllowAutoRedirect = $false; $h.CookieContainer = $sess.S.Cookies
    $c = [System.Net.Http.HttpClient]::new($h)
    $resp = $c.GetAsync("$base$path").Result
    $res = @{ Code = [int]$resp.StatusCode; Loc = $(if ($resp.Headers.Location) { $resp.Headers.Location.ToString() } else { '' }); Body = $resp.Content.ReadAsStringAsync().Result }
    $c.Dispose(); return $res
}

$admin = Login 'admin' $env:SMOKE_PASS

# 1) 工单流转：取一条，改成 HANDLING，再改回 WAITING
$list = (Invoke-WebRequest -Uri "$base/api/cs/tickets/all?page=1&size=1" -WebSession $admin.S).Content | ConvertFrom-Json
$no = $list.tickets[0].ticketNo
$r1 = Send $admin 'POST' "/api/cs/tickets/$no/status" @{ status = 'HANDLING' }
"流转 $no -> HANDLING : [$($r1.Code)] $($r1.Text)"
$r2 = Send $admin 'POST' "/api/cs/tickets/$no/status" @{ status = 'WAITING' }
"回滚 $no -> WAITING : [$($r2.Code)] $($r2.Text)"
$r3 = Send $admin 'POST' "/api/cs/tickets/$no/status" @{ status = 'BOGUS' }
"非法状态 : [$($r3.Code)] $($r3.Text)"
$r4 = Send $admin 'POST' "/api/cs/tickets/QH-NOT-EXIST/status" @{ status = 'CLOSED' }
"不存在的工单 : [$($r4.Code)] $($r4.Text)"

# 2) 页面可达 + 关键节点是否真的在 HTML 里
foreach ($p in @('/index.html','/ops.html','/knowledge.html','/chat.html','/cs.html','/cs-agent.html','/admin/audit.html')) {
    $pg = Page $admin $p
    "{0,-22} [{1}] {2}" -f $p, $pg.Code, $pg.Loc
}
$opsHtml = (Page $admin '/ops.html').Body
"ops 含 cacheGrid=" + $opsHtml.Contains('cacheGrid') + " verifyBtn=" + $opsHtml.Contains('verifyBtn') + " bm25W=" + $opsHtml.Contains('bm25W') + " fbSrvGrid=" + $opsHtml.Contains('fbSrvGrid')
$idx = (Page $admin '/index.html').Body
"index 含 rtModel=" + $idx.Contains('rtModel')
$kb = (Page $admin '/knowledge.html').Body
"knowledge 含 docModal=" + $kb.Contains('docModal') + " 旧文案'未实现'=" + $kb.Contains('未实现')
$audit = (Page $admin '/admin/audit.html').Body
"audit 含 导出/分页=" + $audit.Contains('exportBtn') + "/" + $audit.Contains('pagerInfo')

# 3) viewer1：页面拦截
$viewer = Login 'viewer1' $env:SMOKE_VIEWER_PASS
foreach ($p in @('/cs-agent.html','/admin/audit.html','/ops.html')) {
    $pg = Page $viewer $p
    "viewer1 {0,-20} [{1}] -> {2}" -f $p, $pg.Code, $pg.Loc
}