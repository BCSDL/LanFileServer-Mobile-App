@echo off
setlocal
powershell -NoProfile -ExecutionPolicy Bypass -File "%~dp0scripts\New-Mobile-Packages.ps1" %*
exit /b %ERRORLEVEL%
