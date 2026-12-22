#!/usr/bin/env bash
# 製品Server（実物）との結合試験。合成データ、loopback のみ。
#   ROMRAIDER_SRC=<RomRaiderのソース> ROMLOGGER_SERVER_PATH=<Serverのcheckout> scripts/product/test-e2e.sh
# DATABASE_URL があればそのDB（名前は *_w1e2e）を使う。無ければ使い捨ての PostgreSQL 16 を起動し、終わったら消す。
# --guard-only: 接続先の検査だけを試す（DBもServerも不要）
set -euo pipefail
cd "$(dirname "$0")/../.."
ROOT="$PWD"
E2E="$ROOT/tests/w1/e2e_real_server.py"

guard_tests() {
  local url
  for url in "" "postgresql://u@db.example:5432/x_w1e2e" "postgresql://u@127.0.0.1:5432/romlogger" \
    "postgresql://u@127.0.0.1:5432/x_w1e2e?host=db.example" "postgresql://u@127.0.0.1,db.example/x_w1e2e" \
    "postgresql:///x_w1e2e" "host=127.0.0.1 dbname=x_w1e2e" "postgresql://u@127.0.0.1/prod%5fw1e2e"; do
    if DATABASE_URL="$url" python3 "$E2E" --guard-only >/dev/null 2>&1; then echo "FAIL: accepted $url" >&2; exit 1; fi
  done
  if PGHOSTADDR=192.0.2.1 DATABASE_URL=postgresql://u@127.0.0.1/x_w1e2e python3 "$E2E" --guard-only >/dev/null 2>&1; then echo "FAIL: accepted PGHOSTADDR" >&2; exit 1; fi
  DATABASE_URL=postgresql://u@127.0.0.1:5432/x_w1e2e python3 "$E2E" --guard-only
}
guard_tests
[ "${1:-}" != --guard-only ] || exit 0
: "${ROMRAIDER_SRC:?path to the pinned RomRaider source}" "${ROMLOGGER_SERVER_PATH:?path to the pinned RomRaiderServer checkout}"
ROMLOGGER_SERVER_PATH="$(cd "$ROMLOGGER_SERVER_PATH" && pwd)"; export ROMLOGGER_SERVER_PATH

WORK="$(mktemp -d)"; PG=""
cleanup() {
  if [ -n "$PG" ]; then as_pg "$PG_BIN/pg_ctl" -D "$PG/data" -m immediate stop >/dev/null 2>&1 || true; rm -rf "$PG"; fi
  rm -rf "$WORK"
}
trap cleanup EXIT

# --- Python（Serverの依存）。CIでは W1_PYTHON で用意済みのものを渡す
if [ -z "${W1_PYTHON:-}" ]; then
  VENV="${XDG_CACHE_HOME:-$HOME/.cache}/romlogger-w1/venv"
  [ -x "$VENV/bin/python" ] || { "$(command -v python3.12 || command -v python3)" -m venv "$VENV"; "$VENV/bin/pip" install -q -r "$ROMLOGGER_SERVER_PATH/requirements.txt"; }
  W1_PYTHON="$VENV/bin/python"
fi

# --- PostgreSQL（root では動かないので postgres か nobody で起動する）
if [ -z "${DATABASE_URL:-}" ]; then
  PG_BIN="${PG_BIN:-/usr/lib/postgresql/16/bin}"
  PG_USER="$(id -un)"; if [ "$(id -u)" = 0 ]; then PG_USER=postgres; id postgres >/dev/null 2>&1 || PG_USER=nobody; fi
  as_pg() { if [ "$(id -u)" = 0 ]; then (cd / && runuser -u "$PG_USER" -- "$@"); else "$@"; fi; }
  PG="$(mktemp -d /tmp/w1pg.XXXXXX)"; [ "$(id -u)" != 0 ] || chown "$PG_USER" "$PG"
  PORT="$(python3 -c 'import socket; s=socket.socket(); s.bind(("127.0.0.1",0)); print(s.getsockname()[1])')"
  as_pg "$PG_BIN/initdb" -D "$PG/data" -U w1 -E UTF8 --locale=C --auth=trust --no-sync >/dev/null
  as_pg "$PG_BIN/pg_ctl" -D "$PG/data" -w -l "$PG/log" -o "-c listen_addresses=127.0.0.1 -c port=$PORT -c unix_socket_directories=$PG" start >/dev/null
  as_pg "$PG_BIN/createdb" -h 127.0.0.1 -p "$PORT" -U w1 local_w1e2e
  export DATABASE_URL="postgresql://w1@127.0.0.1:$PORT/local_w1e2e"
fi

# --- 試験対象。W1_PREBUILT=1 なら作り直さない（同じ実行内で package.sh が済んでいるとき）
bash scripts/product/build-romraider.sh "$ROMRAIDER_SRC" "$WORK/rr" 64
if [ -z "${W1_PREBUILT:-}" ]; then
  cp "$WORK/rr/RomRaider.jar" lib/RomRaider.jar
  bash build.sh >/dev/null
  bash scripts/product/build-app.sh
fi
# 模擬ECUと隔離した RomRaider 設定（試験専用。配布物には入れない）
bash scripts/product/build-fake-ecu.sh "$WORK/rr" "$WORK/fake"

export W1_RR_DIR="$WORK/rr" W1_RR_HOME="$WORK/fake/home" W1_FAKE_ECU_JAR="$WORK/fake/fake-ecu.jar"
export W1_PARAMS=P1,P3,P4   # 先頭2つは模擬ECUの設定で最初から選ばれている。計画では2項目と3項目を交互に使う
export W1_AGENT_JAR="$ROOT/dist/rrbridge.jar" W1_APP_JAR="$ROOT/build/product/romlogger-app.jar"
RUN=("$W1_PYTHON" "$E2E")
[ -n "${DISPLAY:-}" ] || RUN=(xvfb-run -a -s "-screen 0 1280x1024x24" "${RUN[@]}")
"${RUN[@]}"
