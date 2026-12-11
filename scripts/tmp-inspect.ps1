$base = 'http://localhost:8080'
$s = $null
$r = Invoke-WebRequest -Uri "$base/api/auth/login" -Method Post -Body (@{username='admin';password=$env:SMOKE_PASS} | ConvertTo-Json) -ContentType 'application/json' -SessionVariable s
(Invoke-WebRequest -Uri "$base/api/auth/admin/roles?page=1&size=100" -WebSession $s).Content