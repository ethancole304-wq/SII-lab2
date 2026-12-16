@echo off
setlocal
cd /d "%~dp0" || exit /b 1
set "TIMETABLE_JAVA=java"
if defined JAVA_HOME set "TIMETABLE_JAVA=%JAVA_HOME%\bin\java.exe"
chcp 65001 >nul
"%TIMETABLE_JAVA%" -Dfile.encoding=UTF-8 -Dstdin.encoding=UTF-8 -cp "bin;lib\jade.jar" timetable.Server %*
