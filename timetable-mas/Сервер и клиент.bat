@echo off
setlocal
chcp 65001 >nul
powershell.exe -NoLogo -NoProfile -ExecutionPolicy Bypass -File "%~dp0launch.ps1" -Mode Server %*
set "TIMETABLE_EXIT=%ERRORLEVEL%"
if not "%TIMETABLE_EXIT%"=="0" pause
exit /b %TIMETABLE_EXIT%
