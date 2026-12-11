@echo off
rem Double-click to stop all services in reverse order: gateway -> eval -> chat -> knowledge
call "%~dp0serve.bat" down %*
rem Keep the window open only when launched by double-click (cmd /c), not from a console
echo %CMDCMDLINE% | find /i "/c" >nul
if not errorlevel 1 pause