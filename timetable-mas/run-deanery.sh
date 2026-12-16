#!/bin/sh
cd "$(dirname "$0")"
exec "${JAVA_HOME:+$JAVA_HOME/bin/}java" -Dfile.encoding=UTF-8 -cp "bin:lib/jade.jar" timetable.Deanery "$@"
