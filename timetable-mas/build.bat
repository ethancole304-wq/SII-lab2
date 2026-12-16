@echo off
setlocal
cd /d "%~dp0" || exit /b 1
set "TIMETABLE_JAVAC=javac"
if defined JAVA_HOME set "TIMETABLE_JAVAC=%JAVA_HOME%\bin\javac.exe"
if not exist bin mkdir bin
"%TIMETABLE_JAVAC%" -encoding UTF-8 -cp lib\jade.jar -d bin src\timetable\*.java src\timetable\agents\*.java src\timetable\model\*.java vendor\jade\src\jade\core\GADT.java
if errorlevel 1 exit /b 1
if not exist bin\timetable\web mkdir bin\timetable\web
copy /y src\timetable\web\schedule.css bin\timetable\web\ >nul || exit /b 1
copy /y src\timetable\web\schedule.js bin\timetable\web\ >nul || exit /b 1
echo BUILD OK: classes in bin
