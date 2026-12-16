@echo off
setlocal
powershell.exe -NoProfile -ExecutionPolicy Bypass -File "%~dp0scripts\Get-iOS-Package.ps1"
set "result=%ERRORLEVEL%"
pause
exit /b %result%
