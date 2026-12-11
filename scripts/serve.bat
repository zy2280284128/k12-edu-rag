@echo off
rem ===========================================================================
rem  Double-click friendly wrapper for serve.ps1
rem    serve.bat            -> status
rem    serve.bat up         -> start in order
rem    serve.bat down       -> stop in reverse order
rem    serve.bat restart
rem    serve.bat logs -Service chat-service
rem
rem  Prefers PowerShell 7. On a machine without pwsh it falls back to the
rem  built-in 5.1, running a UTF8-BOM temp copy so the Chinese text in the
rem  script does not turn into mojibake (5.1 reads .ps1 as ANSI by default).
rem ===========================================================================
setlocal
chcp 65001 >nul
set "DIR=%~dp0"
set "PS1=%DIR%serve.ps1"
set "RC=0"

set "PWSH="
for %%P in (pwsh.exe) do if not defined PWSH set "PWSH=%%~$PATH:P"
if not defined PWSH if exist "%ProgramFiles%\PowerShell\7\pwsh.exe" set "PWSH=%ProgramFiles%\PowerShell\7\pwsh.exe"
if not defined PWSH if exist "%LOCALAPPDATA%\Microsoft\WindowsApps\pwsh.exe" set "PWSH=%LOCALAPPDATA%\Microsoft\WindowsApps\pwsh.exe"

if not defined PWSH goto :legacy

"%PWSH%" -NoProfile -ExecutionPolicy Bypass -File "%PS1%" %*
set "RC=%errorlevel%"
goto :done

:legacy
set "PSEXE=%SystemRoot%\System32\WindowsPowerShell\v1.0\powershell.exe"
if not exist "%PSEXE%" set "PSEXE=powershell.exe"
echo [warn] PowerShell 7 (pwsh) not found - falling back to Windows PowerShell 5.1
"%PSEXE%" -NoProfile -ExecutionPolicy Bypass -Command "$d='%DIR%'; $t=Join-Path $d '.serve.tmp.ps1'; [IO.File]::WriteAllText($t,[IO.File]::ReadAllText((Join-Path $d 'serve.ps1'),[Text.Encoding]::UTF8),(New-Object Text.UTF8Encoding($true))); try { & $t %* } finally { Remove-Item -LiteralPath $t -Force -ErrorAction SilentlyContinue }"
set "RC=%errorlevel%"

:done
rem No pause here on purpose: serve.bat is also used by automation.
rem The double-click entries (start.bat / stop.bat) handle pausing themselves.
endlocal & exit /b %RC%