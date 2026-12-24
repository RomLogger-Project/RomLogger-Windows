#!/usr/bin/env bash
# アプリの自己試験（合成データ、ループバックのみ）。必要: JDK 9以上、lib/sqlite-jdbc.jar
set -euo pipefail
cd "$(dirname "$0")/../.."
bash scripts/product/build-app.sh
sep=":"; case "$(uname -s)" in MINGW*|MSYS*|CYGWIN*) sep=";";; esac
out=build/product/app-test
rm -rf "$out" && mkdir -p "$out"
javac -Xlint:-options --release 8 -encoding UTF-8 -cp "build/product/app-classes${sep}lib/sqlite-jdbc.jar" -d "$out" src/test/java/net/neristal/rrbridge/app/*.java
"${JAVA:-java}" -Dfile.encoding=UTF-8 -Dstdout.encoding=UTF-8 -cp "$out${sep}build/product/app-classes${sep}lib/sqlite-jdbc.jar" net.neristal.rrbridge.app.AppTest
