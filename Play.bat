@echo off
setlocal
powershell.exe -NoLogo -NoProfile -ExecutionPolicy RemoteSigned -File "%~dp0tools\table.ps1" Play
if not errorlevel 1 exit /b 0
if not defined POKERBABY_NO_BROWSER pause
exit /b 1
