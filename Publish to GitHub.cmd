@echo off
rem Checks the code for private data, then uploads it to the private GitHub repository.
cd /d "%~dp0"
set "GITBASH=%ProgramFiles%\Git\bin\bash.exe"
if not exist "%GITBASH%" set "GITBASH=%LocalAppData%\Programs\Git\bin\bash.exe"
if not exist "%GITBASH%" (echo Git for Windows is needed: https://git-scm.com/download/win & pause & exit /b 1)
"%GITBASH%" tools/publish-github.sh
pause
