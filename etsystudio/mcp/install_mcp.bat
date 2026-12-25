@echo off
rem Double-click to set up the Thumbnail Generator MCP server on this PC. Safe to run again.
title Thumbnail Generator MCP setup
cd /d "%~dp0"
set PYTHONUTF8=1
py -3 --version >nul 2>&1 && (py -3 setup_mcp.py & goto end)
python --version >nul 2>&1 && (python setup_mcp.py & goto end)
echo Python was not found. Install Python 3.10 or newer from python.org, then run this again.
:end
echo.
pause
