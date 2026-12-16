#!/bin/sh
# Экспорт схем в PNG с внедрённым XML draw.io (файл .drawio.png открывается в draw.io как схема)
set -eu
cd "$(dirname "$0")/diagrams"
DRAWIO="${DRAWIO:-/c/Program Files/draw.io/draw.io.exe}"
for f in *.drawio; do
  "$DRAWIO" -x -f png -e -b 12 -s 2 -o "${f}.png" "$f" 2>/dev/null
done
ls -la
