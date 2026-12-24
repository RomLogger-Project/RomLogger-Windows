#!/usr/bin/env bash
# romlogger-app.jar（アプリ、RomRaider非依存）を build/product/ に作る。必要: JDK 9以上、lib/sqlite-jdbc.jar
set -euo pipefail
cd "$(dirname "$0")/../.."
[ -f lib/sqlite-jdbc.jar ] || bash scripts/fetch-deps.sh
out=build/product/app-classes
rm -rf "$out" && mkdir -p "$out"
find src/main/java/net/neristal/rrbridge/common src/main/java/net/neristal/rrbridge/app -name '*.java' > build/product/app-sources.txt
javac -Xlint:all,-options,-serial,-try --release 8 -encoding UTF-8 -cp lib/sqlite-jdbc.jar -d "$out" @build/product/app-sources.txt
printf 'Main-Class: net.neristal.rrbridge.app.Main\nClass-Path: sqlite-jdbc.jar\n' > build/product/app-manifest.txt
jar cfm build/product/romlogger-app.jar build/product/app-manifest.txt -C "$out" .
cp lib/sqlite-jdbc.jar build/product/
echo "build/product/romlogger-app.jar"
