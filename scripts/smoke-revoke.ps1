# 撤权时效验证：重置密码后旧 token 立即失效（token_version 生效）
$ErrorActionPreference = "Continue"
$b = "http://localhost:8080"

function Login($u, $p) {
    $body = @{ username = $u; password = $p } | ConvertTo-Json
    return Invoke-WebRequest -Uri "$b/api/auth/login" -Method Post -ContentType "application/json" -Body $body -SessionVariable sv -UseBasicParsing -SkipHttpErrorCheck -PassThru:$false |
        Select-Object -Property StatusCode
}

$vl = Invoke-WebRequest -Uri "$b/api/auth/login" -Method Post -ContentType "application/json" `
    -Body (@{ username = "viewer1"; password = $env:SMOKE_VIEWER_PASS } | ConvertTo-Json) -SessionVariable v -UseBasicParsing -SkipHttpErrorCheck
Write-Host "viewer 登录: $($vl.StatusCode)"
$me = Invoke-WebRequest -Uri "$b/api/auth/me" -WebSession $v -UseBasicParsing -SkipHttpErrorCheck
Write-Host "改密前 /me: $($me.StatusCode)"

$al = Invoke-WebRequest -Uri "$b/api/auth/login" -Method Post -ContentType "application/json" `
    -Body (@{ username = "admin"; password = $env:SMOKE_PASS } | ConvertTo-Json) -SessionVariable a -UseBasicParsing -SkipHttpErrorCheck
$acsrf = ($a.Cookies.GetCookies($b) | Where-Object { $_.Name -eq "airag_csrf" }).Value

$rst = Invoke-WebRequest -Uri "$b/api/auth/admin/users/2/reset-password" -Method Post -ContentType "application/json" `
    -Body (@{ newPassword = "Temp@12345" } | ConvertTo-Json) -Headers @{ "X-CSRF-Token" = $acsrf } -WebSession $a -UseBasicParsing -SkipHttpErrorCheck
Write-Host "管理员重置密码: $($rst.StatusCode) $($rst.Content)"

$me2 = Invoke-WebRequest -Uri "$b/api/auth/me" -WebSession $v -UseBasicParsing -SkipHttpErrorCheck
Write-Host "改密后旧会话 /me: $($me2.StatusCode) $($me2.Content)"

$nl = Invoke-WebRequest -Uri "$b/api/auth/login" -Method Post -ContentType "application/json" `
    -Body (@{ username = "viewer1"; password = "Temp@12345" } | ConvertTo-Json) -UseBasicParsing -SkipHttpErrorCheck
Write-Host "用新密码登录: $($nl.StatusCode)"

# 复原密码，保持文档里写的 viewer1 / <演示口令> 可用
$back = Invoke-WebRequest -Uri "$b/api/auth/admin/users/2/reset-password" -Method Post -ContentType "application/json" `
    -Body (@{ newPassword = $env:SMOKE_VIEWER_PASS } | ConvertTo-Json) -Headers @{ "X-CSRF-Token" = $acsrf } -WebSession $a -UseBasicParsing -SkipHttpErrorCheck
Write-Host "复原密码: $($back.StatusCode)"