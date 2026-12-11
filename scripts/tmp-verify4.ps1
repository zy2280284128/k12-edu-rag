$ErrorActionPreference = 'Stop'
$base = 'http://localhost:8080'

function Login($user, $pass) {
    $s = $null
    $r = Invoke-WebRequest -Uri "$base/api/auth/login" -Method Post -Body (@{username=$user;password=$pass} | ConvertTo-Json) -ContentType 'application/json' -SessionVariable s -SkipHttpErrorCheck
    if ($r.StatusCode -ne 200) { throw "login $user failed: $($r.Content)" }
    $csrf = ($s.Cookies.GetCookies($base) | Where-Object { $_.Name -eq 'airag_csrf' }).Value
    return @{ S = $s; H = @{ 'X-CSRF-Token' = $csrf } }
}
function Send($sess, $method, $path, $body) {
    $a = @{ Uri = "$base$path"; Method = $method; WebSession = $sess.S; Headers = $sess.H; SkipHttpErrorCheck = $true }
    if ($body -ne $null) { $a.Body = ($body | ConvertTo-Json -Depth 6); $a.ContentType = 'application/json' }
    $r = Invoke-WebRequest @a
    return @{ Code = $r.StatusCode; Text = ($r.Content -replace '\s+',' ') }
}

$admin = Login 'admin' $env:SMOKE_PASS

# 缓存统计
$c = Send $admin 'GET' '/api/chat/cache/stats' $null
"cache/stats [$($c.Code)] $($c.Text)"

# 同步入库：拿一篇已入库的小文件重放，期望 changed=false
$file = 'D:\file\konwledge\docs\客服语料\01-报名流程与缴费.md'
if (-not (Test-Path $file)) {
    $found = Get-ChildItem -Path 'D:\file\konwledge\docs' -Recurse -Filter *.md | Select-Object -First 1
    if ($found) { $file = $found.FullName }
}
"上传文件：$file"
$form = @{ file = Get-Item $file; force = 'false' }
$r = Invoke-WebRequest -Uri "$base/api/kb/upload-sync" -Method Post -Form $form -WebSession $admin.S -Headers $admin.H -SkipHttpErrorCheck
"upload-sync [$($r.StatusCode)] " + (($r.Content -replace '\s+',' '))

# 改密真实链路：viewer1 改掉再改回来
$v = Login 'viewer1' $env:SMOKE_VIEWER_PASS
$p1 = Send $v 'POST' '/api/auth/password' @{ oldPassword = $env:SMOKE_VIEWER_PASS; newPassword = 'Viewer-N3w-Pass1' }
"viewer1 改密 [$($p1.Code)] $($p1.Text)"
$v2 = Login 'viewer1' 'Viewer-N3w-Pass1'
"用新密码登录：OK"
$p2 = Send $v2 'POST' '/api/auth/password' @{ oldPassword = 'Viewer-N3w-Pass1'; newPassword = $env:SMOKE_VIEWER_PASS }
"viewer1 改回 [$($p2.Code)] $($p2.Text)"
$null = Login 'viewer1' $env:SMOKE_VIEWER_PASS
"旧密码恢复登录：OK"