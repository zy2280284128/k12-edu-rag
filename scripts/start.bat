@echo off
rem Double-click to start all services: knowledge -> chat -> eval -> gateway
call "%~dp0serve.bat" up %*
rem Keep the window open only when launched by double-click (cmd /c), not from a console
echo %CMDCMDLINE% | find /i "/c" >nul
if not errorlevel 1 pause