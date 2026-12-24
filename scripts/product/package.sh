#!/usr/bin/env bash
# Windows 配布ZIPを作る: build/product/romlogger-windows-w1-<sha>.zip と .sha256
# 使い方: scripts/product/package.sh [--version V]
# 必要: JDK 9以上、Python 3.9以上。コンパイルに使う RomRaider は次のどちらか（どちらも配布物には入らない）:
#   lib/RomRaider.jar（インストール先からコピー）、または ROMRAIDER_SRC=<RomRaiderのソース>（固定コミットの git checkout）
set -euo pipefail
cd "$(dirname "$0")/../.."
VERSION="$(sed -n 's/.* VERSION = "\([^"]*\)".*/\1/p' src/main/java/net/neristal/rrbridge/app/AppPaths.java)" # アプリが名乗る版
while [ $# -gt 0 ]; do
  case "$1" in
    --version) VERSION="${2:?--version needs a value}"; shift 2;;
    *) echo "usage: package.sh [--version V]" >&2; exit 2;;
  esac
done
[[ "$VERSION" =~ ^[0-9A-Za-z._-]{1,40}$ ]] || { echo "bad version" >&2; exit 2; }
PY=python3; command -v python3 >/dev/null 2>&1 || PY=python

[ -f lib/sqlite-jdbc.jar ] || bash scripts/fetch-deps.sh
if [ -n "${ROMRAIDER_SRC:-}" ]; then
  RR_OUT="$(mktemp -d)"; trap 'rm -rf "$RR_OUT"' EXIT
  bash scripts/product/build-romraider.sh "$ROMRAIDER_SRC" "$RR_OUT"
  cp "$RR_OUT/RomRaider.jar" lib/RomRaider.jar
fi
bash build.sh                       # dist/rrbridge.jar（build/ を消すので先に実行する）
bash scripts/product/build-app.sh   # build/product/romlogger-app.jar

SHA="$(git rev-parse HEAD)"
[ -z "$(git status --porcelain --untracked-files=no)" ] || SHA="$SHA-dirty"
# ソースから作った jar の版文字列には作った日付が入るので、数字の版とビルド番号だけを書く
rr() { javap -constants -cp lib/RomRaider.jar com.romraider.Version | tr -d '\r' | sed -n "s/.* $1 = \"\([^ \"]*\).*/\1/p"; }
RR_VERSION="$(rr VERSION)"; RR_BUILD="$(rr BUILDNUMBER)"
if [ -n "${ROMRAIDER_SRC:-}" ]; then RR_FROM="source commit $(git -C "$ROMRAIDER_SRC" rev-parse HEAD)"
else RR_FROM="RomRaider.jar sha256 $(sha256sum lib/RomRaider.jar | cut -d' ' -f1)"; fi
"$PY" scripts/product/pack.py build --out build/product --sha "$SHA" --version "$VERSION" \
  --epoch "$(git show -s --format=%ct HEAD)" --agent dist/rrbridge.jar --app build/product/romlogger-app.jar \
  --sqlite lib/sqlite-jdbc.jar --romraider "${RR_VERSION:?} build ${RR_BUILD:?}, $RR_FROM" \
  --javac "$(javac -version 2>&1 | grep '^javac' | tr -d '\r')"
