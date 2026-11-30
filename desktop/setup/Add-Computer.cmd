@echo off
setlocal
powershell.exe -NoLogo -NoProfile -ExecutionPolicy Bypass -File "%~dp0Add-Computer.ps1"
if errorlevel 1 (
  echo.
  pause
)
