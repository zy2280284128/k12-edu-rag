$base = 'http://localhost:8080'
$s = $null
$null = Invoke-WebRequest -Uri "$base/api/auth/login" -Method Post -Body (@{username='admin';password=$env:SMOKE_PASS} | ConvertTo-Json) -ContentType 'application/json' -SessionVariable s
$csrf = ($s.Cookies.GetCookies($base) | Where-Object { $_.Name -eq 'airag_csrf' }).Value
$before = (Invoke-WebRequest -Uri "$base/api/kb/stats" -WebSession $s).Content
"before: $before"
$name = '_架构与复盘.md'
$r = Invoke-WebRequest -Uri "$base/api/kb/documents/$([uri]::EscapeDataString($name))?deleteFile=false" -Method Delete -WebSession $s -Headers @{ 'X-CSRF-Token' = $csrf } -SkipHttpErrorCheck
"delete -> $($r.StatusCode) $($r.Content)"
$after = (Invoke-WebRequest -Uri "$base/api/kb/stats" -WebSession $s).Content
"after: $after"