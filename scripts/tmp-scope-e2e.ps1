$ErrorActionPreference = 'Stop'
$base = 'http://localhost:8080'

function Login($user, $pass) {
    $s = $null
    $body = @{ username = $user; password = $pass } | ConvertTo-Json
    $r = Invoke-WebRequest -Uri "$base/api/auth/login" -Method Post -Body $body -ContentType 'application/json' `
        -SessionVariable s -SkipHttpErrorCheck
    if ($r.StatusCode -ne 200) { throw "login $user -> $($r.StatusCode) $($r.Content)" }
    $csrf = ($s.Cookies.GetCookies($base) | Where-Object { $_.Name -eq 'airag_csrf' }).Value
    return @{ S = $s; H = @{ 'X-CSRF-Token' = $csrf }; Me = ($r.Content | ConvertFrom-Json) }
}

function Send($sess, $method, $path, $body) {
    $a = @{ Uri = "$base$path"; Method = $method; WebSession = $sess.S; Headers = $sess.H; SkipHttpErrorCheck = $true }
    if ($body -ne $null) { $a.Body = ($body | ConvertTo-Json -Depth 6); $a.ContentType = 'application/json' }
    $r = Invoke-WebRequest @a
    $p = ($r.Content -replace '\s+', ' ')
    if ($p.Length -gt 300) { $p = $p.Substring(0, 300) + '...' }
    return @{ Code = $r.StatusCode; Text = $p }
}

$admin = Login 'admin' $env:SMOKE_PASS
$roles = (Invoke-WebRequest -Uri "$base/api/auth/admin/roles?page=1&size=100" -WebSession $admin.S).Content | ConvertFrom-Json
$rid = ($roles | Where-Object { $_.code -eq 'qa_cs_only' }).id
"role id = $rid"

$users = (Invoke-WebRequest -Uri "$base/api/auth/admin/users?page=1&size=100" -WebSession $admin.S).Content
$uj = $users | ConvertFrom-Json
$userList = if ($uj.items) { $uj.items } else { $uj }
$u = $userList | Where-Object { $_.username -eq 'scope_tester' }
"user id = $($u.id) roles = $($u.roles -join ',')"

$patch = Send $admin 'PUT' "/api/auth/admin/users/$($u.id)" @{ roleIds = @($rid) }
"bind role -> $($patch.Code) $($patch.Text)"

$t = Login 'scope_tester' $env:SMOKE_VIEWER_PASS
"me.roles  = " + ($t.Me.roles -join ',')
"me.perms  = " + ($t.Me.perms -join ',')
"me.scopes = " + ($t.Me.scopes -join ',')

$cats = (Invoke-WebRequest -Uri "$base/api/kb/categories" -WebSession $t.S -SkipHttpErrorCheck)
"categories [$($cats.StatusCode)] " + (($cats.Content -replace '\s+',' ').Substring(0, [Math]::Min(400, $cats.Content.Length)))
$docs = (Invoke-WebRequest -Uri "$base/api/kb/documents" -WebSession $t.S -SkipHttpErrorCheck)
"documents [$($docs.StatusCode)] " + ($docs.Content -replace '\s+',' ')

$r = Send $t 'POST' '/api/chat/stream' @{ question = '面试宝典里 TCC 是什么'; conversationId = 'scope-e2e'; categoryId = 'cb1fb5706' }
"跨分类提问 -> $($r.Code) · $($r.Text)"

$r2 = Send $t 'GET' '/api/kb/debug/retrieve?q=退款' $null
"debug 检索 -> $($r2.Code) · $($r2.Text.Substring(0, [Math]::Min(200, $r2.Text.Length)))"