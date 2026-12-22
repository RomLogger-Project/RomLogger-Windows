#!/usr/bin/env bash
# 計測原本の書込み（境目、書込失敗、あふれ、単一Writer）を RomRaider なしで試験する。環境変数 JAVA で実行する java を選べる。
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
native() { printf '%s' "$1"; }; case "$(uname -s)" in MINGW*|MSYS*|CYGWIN*) native() { cygpath -m "$1"; };; esac
mkdir -p "$ROOT/build"; W="$(mktemp -d "$ROOT/build/w1-recorder.XXXXXX")"; mkdir "$W/classes" "$W/data"
R="$(native "$ROOT")"; S="$R/src/main/java/net/neristal/rrbridge"; P="$R/src/test/poc-stubs"
javac --release 8 -Xlint:-options -encoding UTF-8 -d "$(native "$W/classes")" \
  "$P/com/romraider/logger/ecu/EcuLogger.java" "$P/com/romraider/logger/ecu/comms/query/Response.java" \
  "$P/com/romraider/logger/ecu/definition/LoggerData.java" "$P/com/romraider/logger/ecu/ui/handler/DataUpdateHandler.java" \
  "$P/net/neristal/rrbridge/Agent.java" "$S/Util.java" "$S/LinkMonitor.java" "$S/Stream.java" "$S/ProductRecorder.java" "$S/common/Json.java" \
  "$R/src/test/w1/recorder/net/neristal/rrbridge/ProductRecorderTest.java"
"${JAVA:-java}" -cp "$(native "$W/classes")" net.neristal.rrbridge.ProductRecorderTest "$(native "$W/data")"
