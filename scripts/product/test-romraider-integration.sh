#!/usr/bin/env bash
# 本物の RomRaider ロガー画面 ＋ 製品エージェント ＋ 合成ECU の結合試験（約3分）。実車・実ECUには触れない。
# 使い方: test-romraider-integration.sh <romraider-dir> [<rrbridge.jar>]
#   romraider-dir: build-romraider.sh の出力。arch は下の JAVA と一致させる。
#   rrbridge.jar を省くとこのソースから作る。
#   環境変数 JAVA: 試験に使う java（既定 PATH の java。製品と同じ条件にするなら Java 8）
#   Linux で DISPLAY が無ければ Xvfb を使う。RomRaider の二重起動検査（23272番）と重なるので、他の RomRaider は閉じておく。
set -euo pipefail
[ $# -ge 1 ] || { echo "usage: $0 <romraider-dir> [<rrbridge.jar>]" >&2; exit 2; }
ROOT="$(cd "$(dirname "$0")/../.." && pwd)"; RR="$(cd "$1" && pwd)"; JAR="${2:-}"; JAVA="${JAVA:-java}"
SEP=":"; native() { printf '%s' "$1"; }
case "$(uname -s)" in MINGW*|MSYS*|CYGWIN*) SEP=";"; native() { cygpath -m "$1"; };; esac
mkdir -p "$ROOT/build"; W="$(mktemp -d "$ROOT/build/w1-integration.XXXXXX")"; mkdir -p "$W/agent" "$W/test" "$W/run"
echo "work directory: $W"
S="$ROOT/src/main/java/net/neristal/rrbridge"
if [ -z "$JAR" ]; then
  javac --release 8 -Xlint:-options -encoding UTF-8 -cp "$(native "$RR/RomRaider.jar")" -d "$(native "$W/agent")" "$(native "$S")"/*.java "$(native "$S")"/common/*.java
  JAR="$W/rrbridge.jar"; jar cfm "$(native "$JAR")" "$(native "$ROOT/src/main/resources-manifest.txt")" -C "$(native "$W/agent")" .
fi
"$ROOT/scripts/product/build-fake-ecu.sh" "$RR" "$W/fake"
javac --release 8 -Xlint:-options -encoding UTF-8 -d "$(native "$W/test")" "$(native "$S/common/Json.java")" "$(native "$ROOT")"/src/test/w1/integration/net/neristal/rrbridge/w1test/*.java
run=(java -cp "$(native "$W/test")" net.neristal.rrbridge.w1test.RomRaiderIntegrationTest "$JAVA" "$(native "$RR")" "$(native "$JAR")" "$(native "$W/fake/fake-ecu.jar")" "$(native "$W/fake/home")" "$(native "$W/run")")
if [ "$SEP" = ":" ] && [ -z "${DISPLAY:-}" ]; then xvfb-run -a -s "-screen 0 1280x900x24" "${run[@]}"; else "${run[@]}"; fi
