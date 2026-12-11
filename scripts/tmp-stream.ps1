$base = 'http://localhost:8080'
$s = $null
$null = Invoke-WebRequest -Uri "$base/api/auth/login" -Method Post -Body (@{username='admin';password=$env:SMOKE_PASS} | ConvertTo-Json) -ContentType 'application/json' -SessionVariable s
$csrf = ($s.Cookies.GetCookies($base) | Where-Object { $_.Name -eq 'airag_csrf' }).Value
$body = @{ question = '报名流程是怎样的？' } | ConvertTo-Json
$r = Invoke-WebRequest -Uri "$base/api/chat/stream" -Method Post -Body $body -ContentType 'application/json' -WebSession $s -Headers @{ 'X-CSRF-Token' = $csrf } -SkipHttpErrorCheck
"HTTP $($r.StatusCode)"
($r.Content -split "`n") | Where-Object { $_ -match '^event:|"message"' } | Select-Object -First 20 | Out-String -Width 200