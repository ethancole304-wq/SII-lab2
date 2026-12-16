#!/bin/sh
set -eu
cd "$(dirname "$0")"
sh build.sh
exec sh run-server.sh -with-client -incidents data/incidents.txt "$@"
