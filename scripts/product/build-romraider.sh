#!/usr/bin/env bash
# RomRaider のソースから、コンパイルと試験に使う RomRaider 一式を作る（ant 不要）。
# 使い方: build-romraider.sh <romraider-source-dir> <out-dir> [32|64]
#   out-dir はそのまま RomRaider のインストール先として起動できる（RomRaider.jar, lib, i18n, customize ...）。
#   arch は起動するJREの sun.arch.data.model と一致させる（違うとロガーが起動しない）。既定 64。
# 試験専用。RomRaider は GPL v2 で、ここで作った jar を配布物へ入れない。
set -euo pipefail
[ $# -ge 2 ] || { echo "usage: $0 <romraider-source-dir> <out-dir> [32|64]" >&2; exit 2; }
SRC="$(cd "$1" && pwd)"; mkdir -p "$2"; OUT="$(cd "$2" && pwd)"; ARCH="${3:-64}"
case "$ARCH" in 32|64) ;; *) echo "arch must be 32 or 64" >&2; exit 2;; esac
SEP=":"; OS=linux; case "$(uname -s)" in MINGW*|MSYS*|CYGWIN*) SEP=";"; OS=windows;; esac
native() { if [ "$OS" = windows ]; then cygpath -m "$1"; else printf '%s' "$1"; fi; }
[ -f "$SRC/version.properties" ] && [ -f "$SRC/src/main/java/com/romraider/Version.java.template" ] || { echo "not a RomRaider source tree: $SRC" >&2; exit 1; }
case "$OUT/" in "$SRC/"*) echo "out-dir must be outside the source tree" >&2; exit 1;; esac

BUILD="$OUT/.build"; rm -rf "$BUILD"; mkdir -p "$BUILD/classes" "$BUILD/gen/com/romraider"
YEAR="$(date +%Y)"; DAY="$(LC_ALL=C date +%b%d | tr '[:lower:]' '[:upper:]')"
# Version.java.template の @token@ を version.properties の値で置き換える（build.xml の filterset と同じ）
awk -v year="$YEAR" -v day="$DAY" -v arch="$ARCH" '
  NR == FNR { sub(/\r$/, ""); if ($0 !~ /^#/ && (i = index($0, "=")) > 0) v[substr($0, 1, i - 1)] = substr($0, i + 1); next }
  FNR == 1 { v["version.extra"] = day; v["version.extra1"] = year; v["time.year"] = year; v["build.arch"] = arch }
  { while (match($0, /@[a-z0-9._-]+@/)) {
      k = substr($0, RSTART + 1, RLENGTH - 2)
      if (!(k in v)) { print "unknown token " k > "/dev/stderr"; exit 1 }
      $0 = substr($0, 1, RSTART - 1) v[k] substr($0, RSTART + RLENGTH) }
    print }' "$SRC/version.properties" "$SRC/src/main/java/com/romraider/Version.java.template" > "$BUILD/gen/com/romraider/Version.java"

CP=""; JARS=""
for j in "$SRC"/lib/common/*.jar "$SRC/lib/$OS/$ARCH"/*.jar; do
  [ -f "$j" ] || continue
  CP="$CP$(native "$j")$SEP"; JARS="$JARS lib/${j#"$SRC"/lib/}"
done
# 直下に生成済み Version.java が残っていても使わない
find "$SRC/src/main/java" -name '*.java' ! -path "$SRC/src/main/java/com/romraider/Version.java" | while IFS= read -r f; do printf '"%s"\n' "$(native "$f")"; done > "$BUILD/sources"
printf '"%s"\n' "$(native "$BUILD/gen/com/romraider/Version.java")" >> "$BUILD/sources"
javac -nowarn -Xlint:none --release 8 -encoding UTF-8 -cp "$CP" -d "$(native "$BUILD/classes")" "@$(native "$BUILD/sources")"
{ echo "Main-Class: com.romraider.ECUExec"; echo "Class-Path: "; for j in $JARS; do echo "  $j "; done; } > "$BUILD/MANIFEST.MF"
jar cfm "$(native "$OUT/RomRaider.jar")" "$(native "$BUILD/MANIFEST.MF")" -C "$(native "$BUILD/classes")" . -C "$(native "$SRC/src/main/resources")" .
for d in lib i18n customize plugins; do rm -rf "${OUT:?}/$d"; cp -R "$SRC/$d" "$OUT/$d"; done
mkdir -p "$OUT/definitions"
rm -rf "$BUILD"
echo "built $OUT/RomRaider.jar (arch $ARCH)"
