#!/usr/bin/env bash
# 試験専用の合成ECU（-javaagent）と、隔離した RomRaider 設定を作る。
# 使い方: build-fake-ecu.sh <romraider-dir> <out-dir>
#   <out-dir>/fake-ecu.jar      -javaagent:fake-ecu.jar=<制御ポート>（指示の一覧は FakeEcuAgent.java）
#   <out-dir>/home              -Duser.home に渡す。合成定義、P1/P3 を選択済み、自動接続なし
# 既存の起動バッチ越しに使うときは JAVA_TOOL_OPTIONS に -javaagent と -Duser.home と -Dromlogger.source=synthetic を入れる。
set -euo pipefail
[ $# -eq 2 ] || { echo "usage: $0 <romraider-dir> <out-dir>" >&2; exit 2; }
ROOT="$(cd "$(dirname "$0")/../.." && pwd)"; RR="$(cd "$1" && pwd)"; mkdir -p "$2"; OUT="$(cd "$2" && pwd)"
SEP=":"; native() { printf '%s' "$1"; }
case "$(uname -s)" in MINGW*|MSYS*|CYGWIN*) SEP=";"; native() { cygpath -m "$1"; };; esac
T="$ROOT/src/test/w1"; C="$OUT/fake-classes"
[ ! -e "$OUT/home" ] && [ ! -e "$C" ] || { echo "out-dir already used: $OUT (use a new directory)" >&2; exit 1; }
mkdir -p "$C/override" "$OUT/home/.RomRaider" "$OUT/home/csv"
RRJAR="$(native "$RR/RomRaider.jar")"
javac --release 8 -Xlint:-options -encoding UTF-8 -cp "$RRJAR" -d "$(native "$C")" "$(native "$T")"/fake/net/neristal/rrbridge/w1test/*.java
javac --release 8 -Xlint:-options -encoding UTF-8 -cp "$RRJAR$SEP$(native "$C")" -d "$(native "$C/override")" "$(native "$T/override/com/romraider/io/connection/ConnectionManagerFactory.java")"
printf 'Premain-Class: net.neristal.rrbridge.w1test.FakeEcuAgent\n' > "$OUT/fake.mf"
jar cfm "$(native "$OUT/fake-ecu.jar")" "$(native "$OUT/fake.mf")" -C "$(native "$C")" .
cp "$T/fixture/logger_test.xml" "$OUT/home/logger_test.xml"
cat > "$OUT/home/.RomRaider/profile_backup.xml" <<'X'
<?xml version="1.0" encoding="ISO-8859-1"?>
<profile protocol="SSM"><parameters><parameter id="P1" livedata="selected" units="rpm"/><parameter id="P3" livedata="selected" units="km/h"/></parameters></profile>
X
cat > "$OUT/home/.RomRaider/settings.xml" <<X
<?xml version="1.0" encoding="UTF-8"?>
<settings><logger locale="en_US"><serial port="FAKE" refresh="false"/><autoConnectOnStartup value="false"/>
<protocol name="SSM" transport="ISO9141" module="ecu" fastpoll="true" library=""/>
<definition path="$(native "$OUT/home/logger_test.xml")"/><profile path=""/>
<filelogging path="$(native "$OUT/home/csv")" switchid="S20" active="false" absolutetimestamp="false"/><debug level="info"/></logger></settings>
X
echo "built $OUT/fake-ecu.jar"
