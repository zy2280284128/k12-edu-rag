$base = 'http://localhost:8080'
$s = $null
$null = Invoke-WebRequest -Uri "$base/api/auth/login" -Method Post -Body (@{username='admin';password=$env:SMOKE_PASS} | ConvertTo-Json) -ContentType 'application/json' -SessionVariable s
$r = Invoke-WebRequest -Uri "$base/api/eval/status" -WebSession $s
$r.Content