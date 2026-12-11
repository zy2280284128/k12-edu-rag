$base = 'http://localhost:8080'
$s = $null
$null = Invoke-WebRequest -Uri "$base/api/auth/login" -Method Post -Body (@{username='admin';password=$env:SMOKE_PASS} | ConvertTo-Json) -ContentType 'application/json' -SessionVariable s
$csrf = ($s.Cookies.GetCookies($base) | Where-Object { $_.Name -eq 'airag_csrf' }).Value
$h = @{ 'X-CSRF-Token' = $csrf }

# 删除回归用的临时账号（角色保留作模板，无成员即无入口）
$uj = (Invoke-WebRequest -Uri "$base/api/auth/admin/users?page=1&size=100" -WebSession $s).Content | ConvertFrom-Json
$list = if ($uj.items) { $uj.items } else { $uj }
$u = $list | Where-Object { $_.username -eq 'scope_tester' }
if ($u) {
    $r = Invoke-WebRequest -Uri "$base/api/auth/admin/users/$($u.id)" -Method Delete -WebSession $s -Headers $h -SkipHttpErrorCheck
    "delete scope_tester -> $($r.StatusCode) $($r.Content)"
} else {
    "scope_tester 不存在"
}

# 触发一轮四组消融评测（CPU 约 6~10 分钟），状态随后轮询
$r2 = Invoke-WebRequest -Uri "$base/api/eval/run" -Method Post -WebSession $s -Headers $h -SkipHttpErrorCheck
"eval run -> $($r2.StatusCode) $($r2.Content)"