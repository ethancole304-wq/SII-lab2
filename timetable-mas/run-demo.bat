@echo off
setlocal
cd /d "%~dp0" || exit /b 1
call build.bat || exit /b 1
call run-server.bat -with-client -incidents data\incidents.txt %*
