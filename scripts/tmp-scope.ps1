$k = "http://localhost:8081"
function Post($path, $obj) {
    $json = $obj | ConvertTo-Json -Depth 6 -Compress
    $r = Invoke-WebRequest -Uri "$k$path" -Method Post -ContentType "application/json" -Body ([Text.Encoding]::UTF8.GetBytes($json)) -UseBasicParsing -SkipHttpErrorCheck
    "$path $($obj | ConvertTo-Json -Compress) -> $($r.StatusCode) $($r.Content)"
}

Post "/internal/scope/resolve" @{ categoryId = $null; sources = @(); allowedCategories = @("ce7581246") }
Post "/internal/scope/resolve" @{ categoryId = "ce7581246"; sources = @(); allowedCategories = @("ce7581246") }
Post "/internal/scope/resolve" @{ categoryId = $null; sources = @(); allowedCategories = @("ALL") }
Post "/internal/scope/resolve" @{ categoryId = $null; sources = @(); allowedCategories = @("no-such-cat") }

# 取一个非客服语料分类 id，验证跨分类被拒
$cats = (Invoke-WebRequest -Uri "$k/api/kb/categories" -UseBasicParsing -SkipHttpErrorCheck).Content | ConvertFrom-Json
$other = $cats | Where-Object { $_.id -ne "ce7581246" } | Select-Object -First 1
"其他分类: $($other.id) $($other.name)"
Post "/internal/scope/resolve" @{ categoryId = $other.id; sources = @(); allowedCategories = @("ce7581246") }