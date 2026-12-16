#!/bin/sh
set -eu
cd "$(dirname "$0")"
mkdir -p bin
"${JAVA_HOME:+$JAVA_HOME/bin/}javac" -encoding UTF-8 -cp lib/jade.jar -d bin src/timetable/*.java src/timetable/agents/*.java src/timetable/model/*.java vendor/jade/src/jade/core/GADT.java
mkdir -p bin/timetable/web
cp src/timetable/web/schedule.css src/timetable/web/schedule.js bin/timetable/web/
echo "Сборка завершена. Файлы классов в bin"
