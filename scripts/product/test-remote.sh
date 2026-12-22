#!/usr/bin/env bash
# W1-D 遠隔計画（app.remote）の試験。模擬Server・模擬エージェント、loopback のみ。
set -euo pipefail
cd "$(dirname "$0")/../.."
out=build/product-remote; rm -rf "$out"; mkdir -p "$out/main" "$out/test"
sep=":"; case "$(uname -s)" in MINGW*|MSYS*|CYGWIN*) sep=";";; esac
S=src/main/java/net/neristal/rrbridge; T=src/test/java/net/neristal/rrbridge/app/remote
javac --release 8 -Xlint:all,-options -Werror -encoding UTF-8 -d "$out/main" \
 "$S/common/Json.java" "$S/app/Binding.java" "$S/app/AppPaths.java" "$S/app/WireClient.java" "$S"/app/remote/*.java
# 試験は JDK の com.sun.net.httpserver を使うため --release を付けない
javac -encoding UTF-8 -source 8 -target 8 -Xlint:-options -cp "$out/main" -d "$out/test" "$T"/*.java
[ "${1:-}" = --compile-only ] && exit 0
java -Dsun.net.httpserver.nodelay=true -cp "$out/main${sep}$out/test${sep}lib/sqlite-jdbc.jar" net.neristal.rrbridge.app.remote.RemotePlanClientTest
