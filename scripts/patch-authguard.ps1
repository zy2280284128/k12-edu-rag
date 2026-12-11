$ErrorActionPreference = "Stop"
$dir = "D:\workplace\MyAiLearn\api-gateway\src\main\resources\static"
$pages = @("index.html", "chat.html", "cs.html", "knowledge.html", "ops.html", "upload.html")
$utf8 = New-Object System.Text.UTF8Encoding($false)
foreach ($p in $pages) {
    $path = Join-Path $dir $p
    $text = [IO.File]::ReadAllText($path, [Text.Encoding]::UTF8)
    if ($text -match 'auth-guard\.js') { Write-Host "$p 已包含，跳过"; continue }
    $idx = $text.IndexOf('<script src="/js/')
    if ($idx -lt 0) { Write-Host "$p 找不到 script 标签"; continue }
    $tag = '<script src="/js/auth-guard.js?v=1"></script>' + "`r`n"
    $text = $text.Substring(0, $idx) + $tag + $text.Substring($idx)
    [IO.File]::WriteAllText($path, $text, $utf8)
    Write-Host "$p 已插入 auth-guard.js"
}