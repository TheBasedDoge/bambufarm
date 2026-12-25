@echo off
powershell.exe -NoProfile -ExecutionPolicy Bypass -File "%~dp0update-live.ps1" -Setup %*
