# =============================================================================
# PostgreSQL 启动脚本（Windows / PowerShell 7）
#
# 设计目标：这台机器上"怎么启动数据库"没有唯一答案——
#   · 正常情况：注册了 Windows 服务，Start-Service 即可
#   · 服务坏了/没权限：直接 pg_ctl start
#   · 安装被破坏（只剩 data 目录）：要能一眼看出缺什么，而不是抛一堆看不懂的错
# 所以脚本自己按顺序判断，不要靠记命令。
#
# 用法：
#   .\scripts\db-start.ps1                       # 自动判断，等到能连上为止
#   .\scripts\db-start.ps1 -Mode service         # 强制走 Windows 服务（需管理员）
#   .\scripts\db-start.ps1 -Mode direct          # 强制 pg_ctl 直接拉起（需非管理员）
#   .\scripts\db-start.ps1 -PgBin "D:\Program Files\PostgreSQL\19\bin" -DataDir "D:\Program Files\PostgreSQL\19\data"
#   .\scripts\db-start.ps1 -Port 5433 -TimeoutSec 120
#
# 退出码：0 = 已在运行/启动成功；1 = 启动失败（会给出原因与下一步）
# =============================================================================

param(
    [string]$PgBin = "",
    [string]$DataDir = "",
    [ValidateSet("auto", "service", "direct")]
    [string]$Mode = "auto",
    [int]$Port = 5432,
    [int]$TimeoutSec = 60,
    [string]$PgUser = "postgres",
    [switch]$CheckOnly
)

$ErrorActionPreference = "Stop"

function Info($m) { Write-Host "  $m" }
function Ok($m)   { Write-Host "  $m" -ForegroundColor Green }
function Warn($m) { Write-Host "  $m" -ForegroundColor Yellow }
function Bad($m)  { Write-Host "  $m" -ForegroundColor Red }

$IsAdmin = (New-Object Security.Principal.WindowsPrincipal(
        [Security.Principal.WindowsIdentity]::GetCurrent())
    ).IsInRole([Security.Principal.WindowsBuiltInRole]::Administrator)

Write-Host "`n=== PostgreSQL 启动检查 (port=$Port, admin=$IsAdmin) ===`n" -ForegroundColor Cyan

# ---------------------------------------------------------------------------
# 1. 已经在跑？先探活，避免重复启动把端口搞冲突
#
# 这里踩过一个坑，值得留个注释：
# 原来直接拿 "Program Files 下的 pg_isready.exe" 做探活，但这台机器上那套安装
# 缺了 12 个依赖 DLL，进程一启动就 0xC0000135 崩溃，退出码非 0，
# 于是脚本把"数据库明明在跑"判定成"没在跑"，还去尝试二次启动（结果撞 postmaster.pid 报失败）。
# 现在改为：有 pg_isready 就用它的退出码（0=接受连接），没有或跑不起来就退化成 TCP 探端口。
# ---------------------------------------------------------------------------
function Test-PortOpen([int]$p) {
    $client = New-Object System.Net.Sockets.TcpClient
    try {
        $iar = $client.BeginConnect("127.0.0.1", $p, $null, $null)
        if (-not $iar.AsyncWaitHandle.WaitOne(1200)) { return $false }
        $client.EndConnect($iar)
        return $true
    } catch {
        return $false
    } finally {
        $client.Close()
    }
}

function Test-PgReady([string]$binDir) {
    if ($binDir) {
        $exe = Join-Path $binDir "pg_isready.exe"
        if (Test-Path $exe) {
            $out = & $exe -h 127.0.0.1 -p $Port 2>&1
            $code = $LASTEXITCODE
            if ($code -eq 0) { return $true }
            # 2/3 = 无响应/未尝试（实例没起），1 = 明确拒绝（还在启动中）
            if ($code -eq 1 -or $code -eq 2 -or $code -eq 3) {
                return (Test-PortOpen $Port)
            }
            # 其他情况视为该二进制自身跑不起来，退化成探端口
            return (Test-PortOpen $Port)
        }
    }
    return (Test-PortOpen $Port)
}

if (Test-PgReady $PgBin) {
    Ok "数据库已在 127.0.0.1:$Port 正常响应，无需启动。"
    exit 0
}

# ---------------------------------------------------------------------------
# 2. 定位安装
#    三种来源都要覆盖，少一种就会"明明装着却找不到"：
#      a) 正在运行的进程（最可靠：直接问进程它从哪来）
#      b) 标准安装目录 PostgreSQL\<版本>
#      c) 盘根下的绿色/手工解压目录（本机就是 D:\pg19，既不在 Program Files 也不叫 PostgreSQL）
#    并且 data 目录不一定在 home\data，要能从进程命令行里解析 -D。
# ---------------------------------------------------------------------------
function Get-DataDirFromProcess {
    $p = Get-CimInstance Win32_Process -Filter "Name='postgres.exe'" -ErrorAction SilentlyContinue |
        Select-Object -First 1
    if (-not $p -or -not $p.CommandLine) { return $null }
    $m = [regex]::Match($p.CommandLine, '-D\s+"([^"]+)"')
    if ($m.Success) { return $m.Groups[1].Value }
    $m = [regex]::Match($p.CommandLine, '-D\s+(\S+)')
    if ($m.Success) { return $m.Groups[1].Value }
    return $null
}

function Get-Candidates {
    $roots = [System.Collections.Generic.List[string]]::new()

    # a) 运行中的进程
    $proc = Get-Process postgres -ErrorAction SilentlyContinue | Select-Object -First 1
    if ($proc -and $proc.Path) {
        $rootDir = Split-Path -Parent (Split-Path -Parent $proc.Path)
        if ($rootDir -and -not $roots.Contains($rootDir)) { $roots.Add($rootDir) }
    }

    # b) 标准安装目录
    foreach ($base in @("D:\Program Files\PostgreSQL", "C:\Program Files\PostgreSQL",
            "D:\PostgreSQL", "C:\PostgreSQL")) {
        if (Test-Path $base) {
            foreach ($d in (Get-ChildItem $base -Directory -ErrorAction SilentlyContinue | Sort-Object Name -Descending)) {
                if (-not $roots.Contains($d.FullName)) { $roots.Add($d.FullName) }
            }
        }
    }

    # c) 盘根下一层里带 bin\postgres.exe 的目录
    foreach ($drive in @("D:\", "C:\")) {
        if (-not (Test-Path $drive)) { continue }
        foreach ($d in (Get-ChildItem $drive -Directory -ErrorAction SilentlyContinue)) {
            if (Test-Path (Join-Path $d.FullName "bin\postgres.exe")) {
                if (-not $roots.Contains($d.FullName)) { $roots.Add($d.FullName) }
            }
        }
    }

    $fromProc = Get-DataDirFromProcess

    foreach ($r in $roots) {
        $bin = Join-Path $r "bin"
        $localData = Join-Path $r "data"
        $data = $null

        # data 目录解析（绿色版很常见：程序在 D:\pg19，data 还在原来 Program Files 下）
        if ($DataDir -and (Test-Path (Join-Path $DataDir "PG_VERSION"))) {
            $data = $DataDir
        } elseif (Test-Path (Join-Path $localData "PG_VERSION")) {
            $data = $localData
        } elseif ($fromProc -and (Test-Path (Join-Path $fromProc "PG_VERSION"))) {
            $data = $fromProc
        } else {
            # 按大版本号去标准位置找同名集群（D:\pg19 -> 19）
            $major = if ($r -match '(\d+)\s*$') { $Matches[1] } else { $null }
            if ($major) {
                foreach ($base in @("D:\Program Files\PostgreSQL", "C:\Program Files\PostgreSQL")) {
                    $cand = Join-Path $base "$major\data"
                    if (Test-Path (Join-Path $cand "PG_VERSION")) {
                        $ver = (Get-Content (Join-Path $cand "PG_VERSION") -First 1).Trim()
                        if ($ver -eq $major) { $data = $cand; break }
                    }
                }
            }
            if (-not $data) { $data = $localData }
        }

        [pscustomobject]@{
            Home      = $r
            Bin       = $bin
            Data      = $data
            HasServer = (Test-Path (Join-Path $bin "postgres.exe"))
            HasCtl    = (Test-Path (Join-Path $bin "pg_ctl.exe"))
            HasData   = (Test-Path (Join-Path $data "PG_VERSION"))
        }
    }
}

$candidates = Get-Candidates

if ($PgBin) {
    $rootDir = Split-Path -Parent $PgBin
    if (-not $DataDir) { $DataDir = Join-Path $rootDir "data" }
    $candidates = @([pscustomobject]@{
            Home = $rootDir; Bin = $PgBin; Data = $DataDir
            HasServer = (Test-Path (Join-Path $PgBin "postgres.exe"))
            HasCtl    = (Test-Path (Join-Path $PgBin "pg_ctl.exe"))
            HasData   = (Test-Path (Join-Path $DataDir "PG_VERSION"))
        })
}

$target = $candidates | Where-Object { $_.HasServer -and $_.HasCtl -and $_.HasData } | Select-Object -First 1

# 只体检不启动：排查"装了但脚本找不到"时最有用
if ($CheckOnly) {
    Write-Host "  探测结果（共 $($candidates.Count) 个候选目录）："
    foreach ($c in $candidates) {
        $ok = $c.HasServer -and $c.HasCtl -and $c.HasData
        Write-Host ("    [{0}] {1}" -f $(if ($ok) { "可用" } else { "不完整" }), $c.Home) `
            -ForegroundColor $(if ($ok) { "Green" } else { "DarkGray" })
        Write-Host ("         bin={0}" -f $c.Bin) -ForegroundColor DarkGray
        Write-Host ("         data={0}  (PG_VERSION={1})" -f $c.Data, $c.HasData) -ForegroundColor DarkGray
    }
    if ($target) { Ok "将使用：$($target.Home)" } else { Bad "没有可用安装" }
    exit $(if ($target) { 0 } else { 1 })
}

if (-not $target) {
    Bad "在本机找不到可用的 PostgreSQL 服务端安装。"
    Write-Host ""

    # 顺带把"注册了服务但程序已经不在了"的僵尸服务列出来——
    # 这台机器上就有一个（指向已被删除的 PG17 目录），不知道的话会一直以为是权限问题。
    $stale = @()
    foreach ($s in (Get-CimInstance Win32_Service -Filter "Name LIKE 'postgresql%'" -ErrorAction SilentlyContinue)) {
        if (-not $s.PathName) { continue }
        $m = [regex]::Match($s.PathName, '"([^"]+\.exe)"')
        $exe = if ($m.Success) { $m.Groups[1].Value } else { ($s.PathName -split '\s+')[0] }
        if ($exe -and -not (Test-Path $exe)) {
            $stale += [pscustomobject]@{ Name = $s.Name; State = $s.State; Exe = $exe }
        }
    }
    if ($stale.Count -gt 0) {
        Write-Host "  另外发现「僵尸服务」（注册信息还在，程序文件已不存在，启动必然失败）：" -ForegroundColor Yellow
        foreach ($s in $stale) {
            Write-Host ("    {0} [{1}]  ->  {2}" -f $s.Name, $s.State, $s.Exe) -ForegroundColor DarkGray
        }
        Write-Host "    重装同名版本后可直接复用；否则用管理员执行 sc.exe delete <服务名> 清理。" -ForegroundColor DarkGray
        Write-Host ""
    }

    if ($candidates.Count -gt 0) {
        Write-Host "  已发现的目录情况：" -ForegroundColor Yellow
        foreach ($c in $candidates) {
            $miss = @()
            if (-not $c.HasServer) { $miss += "postgres.exe" }
            if (-not $c.HasCtl) { $miss += "pg_ctl.exe" }
            if (-not $c.HasData) { $miss += "data\PG_VERSION" }
            Write-Host ("    {0}`n      缺: {1}" -f $c.Home, ($miss -join ", ")) -ForegroundColor DarkGray
        }
        Write-Host ""
        Write-Host "  说明：data 目录还在、只缺 exe，说明**数据没丢**，只是服务端程序被删了。" -ForegroundColor Yellow
        Write-Host "  处理：重跑 PostgreSQL 安装包（安装时不要勾选删除 data 目录），装完再执行本脚本。" -ForegroundColor Yellow
        Write-Host "        若装到别的目录，用 -PgBin 指过去：.\scripts\db-start.ps1 -PgBin '<新目录>\bin'" -ForegroundColor Yellow
    } else {
        Write-Host "  本机没有任何 PostgreSQL 安装目录。请先安装（16 及以上 + pgvector 扩展）。" -ForegroundColor Yellow
    }
    Write-Host ""
    exit 1
}

Info "安装目录：$($target.Home)"
Info "数据目录：$($target.Data)"
$PgCtl = Join-Path $target.Bin "pg_ctl.exe"

# data 目录可写性：postgres 启动时要写 postmaster.pid / 日志
$probe = Join-Path $target.Data "_wtest.tmp"
try {
    Set-Content -LiteralPath $probe -Value "x" -ErrorAction Stop
    Remove-Item -LiteralPath $probe -Force -ErrorAction SilentlyContinue
} catch {
    Warn "数据目录不可写（$($target.Data)），直接用当前用户启动会失败，建议走服务方式或调整 ACL。"
}

# ---------------------------------------------------------------------------
# 3. 找对应的 Windows 服务（ImagePath 指向本安装的 pg_ctl.exe）
# ---------------------------------------------------------------------------
$service = Get-CimInstance Win32_Service -Filter "Name LIKE 'postgresql%'" -ErrorAction SilentlyContinue |
    Where-Object { $_.PathName -and $_.PathName -like "*$($target.Bin)*pg_ctl.exe*" } |
    Select-Object -First 1

if ($service) { Info "匹配到服务：$($service.Name)（当前 $($service.State)）" }
else { Warn "没有找到指向本安装的 Windows 服务" }

# ---------------------------------------------------------------------------
# 4. 决定走哪条路
#    - service：需要管理员；postgres 不允许以管理员身份直接运行，所以提权时只能走服务
#    - direct ：需要非管理员；以管理员跑 postgres 会被直接拒绝
# ---------------------------------------------------------------------------
$chosen = $Mode
if ($Mode -eq "auto") {
    if ($service -and $IsAdmin) { $chosen = "service" }
    elseif ($service -and -not $IsAdmin) { $chosen = "direct" }   # 没权限起服务，先试直接拉
    else { $chosen = "direct" }
}

$logDir = Join-Path $target.Data "log"
New-Item -ItemType Directory -Force -Path $logDir | Out-Null

function Wait-Ready([int]$seconds) {
    $deadline = (Get-Date).AddSeconds($seconds)
    while ((Get-Date) -lt $deadline) {
        if (Test-PgReady $target.Bin) { return $true }
        Start-Sleep -Milliseconds 700
    }
    return $false
}

function Show-PgLog {
    $latest = Get-ChildItem $logDir -Filter *.log -ErrorAction SilentlyContinue |
        Sort-Object LastWriteTime -Descending | Select-Object -First 1
    if ($latest) {
        Write-Host "  最近日志（$($latest.Name)）：" -ForegroundColor DarkGray
        # PostgreSQL 在中文 Windows 上按 OEM 代码页（GBK）写日志，用默认 UTF8 读会是一堆乱码
        Get-Content $latest.FullName -Tail 20 -Encoding oem -ErrorAction SilentlyContinue |
            ForEach-Object { Write-Host "    $_" -ForegroundColor DarkGray }
    }
}

$started = $false

if ($chosen -eq "service") {
    if (-not $service) { $chosen = "direct" }
    elseif (-not $IsAdmin) {
        Warn "当前不是管理员，无法 Start-Service；改用 pg_ctl 直接启动。"
        $chosen = "direct"
    } else {
        Info "启动 Windows 服务：$($service.Name)"
        try { Start-Service -Name $service.Name -ErrorAction Stop }
        catch { Bad "Start-Service 失败：$($_.Exception.Message)" }
        $started = Wait-Ready $TimeoutSec
        if (-not $started) {
            Bad "$TimeoutSec 秒内未就绪。"
            Show-PgLog
            Write-Host "  提示：服务以 $($service.StartName) 身份运行，需确保它对数据目录有完全控制权限。" -ForegroundColor Yellow
            exit 1
        }
    }
}

if (-not $started) {
    if ($IsAdmin) {
        Bad "当前是管理员身份，PostgreSQL 拒绝以管理员权限直接运行（会报 'not permitted'）。"
        Write-Host "  请二选一：" -ForegroundColor Yellow
        Write-Host "    · 以管理员运行：.\scripts\db-start.ps1 -Mode service" -ForegroundColor Yellow
        Write-Host "    · 用普通用户会话运行本脚本（走 pg_ctl 直接启动）" -ForegroundColor Yellow
        exit 1
    }

    $logFile = Join-Path $logDir "pg-start.log"
    Info "pg_ctl start -D `"$($target.Data)`"（日志 $logFile）"
    & $PgCtl start -D $target.Data -l $logFile -w -t $TimeoutSec *> $null
    $started = Wait-Ready $TimeoutSec
    if (-not $started) {
        Bad "启动失败或 $TimeoutSec 秒内未就绪。"
        Show-PgLog
        Write-Host "  常见原因：" -ForegroundColor Yellow
        Write-Host "    · data 目录首次启动时残留 postmaster.pid（上次异常退出）→ 确认无 postgres 进程后删除该文件" -ForegroundColor Yellow
        Write-Host "    · 5432 被别的实例占用 → 本脚本 -Port 只能探活，改端口要改 postgresql.conf" -ForegroundColor Yellow
        Write-Host "    · data 目录权限不足 → 需要该用户对 data 有完全控制" -ForegroundColor Yellow
        exit 1
    }
}

# ---------------------------------------------------------------------------
# 5. 就绪后顺手体检：版本、库清单、两个业务库是否齐
# ---------------------------------------------------------------------------
Ok "数据库已就绪（127.0.0.1:$Port）"

$psql = Join-Path $target.Bin "psql.exe"
$env:PAGER = ""

Write-Host ""
Write-Host "  版本：" -NoNewline
& $psql -U $PgUser -h 127.0.0.1 -p $Port -d postgres -tAc "SELECT version();" 2>$null

$dbs = & $psql -U $PgUser -h 127.0.0.1 -p $Port -d postgres -tAc "SELECT datname FROM pg_database WHERE datistemplate=false ORDER BY 1;" 2>$null
Write-Host "  库清单：" ($dbs -join ", ")

$need = @("knowledgeService", "chatService")
$missing = $need | Where-Object { $dbs -notcontains $_ }
if ($missing.Count -gt 0) {
    Write-Host ""
    Warn "缺少业务库：$($missing -join ', ')"
    Write-Host "  执行（需先设置 PGPASSWORD）：.\sql\db-setup.ps1" -ForegroundColor Yellow
} else {
    Ok "两个业务库都在：knowledgeService / chatService"
    $vec = & $psql -U $PgUser -h 127.0.0.1 -p $Port -d knowledgeService -tAc "SELECT extversion FROM pg_extension WHERE extname='vector';" 2>$null
    if ($vec) { Ok "pgvector 已安装（$vec）" } else { Warn "knowledgeService 里没有 vector 扩展，入库会失败：.\sql\db-setup.ps1" }
}

Write-Host "`n下一步：.\scripts\start-all.ps1   （起四个服务）`n" -ForegroundColor Cyan
exit 0