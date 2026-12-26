@echo off
powershell.exe -NoProfile -File "%~dp0Set-LocalHistory.ps1" -Action Choose
if errorlevel 1 pause
