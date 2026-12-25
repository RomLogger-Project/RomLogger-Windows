#!/usr/bin/env python3
"""配布ZIPの作成と検査。

  pack.py build --out DIR --sha SHA --version V --epoch N --agent JAR --app JAR --sqlite JAR --romraider TEXT --javac TEXT
  pack.py check ZIP

同じjarの中身・同じコミットなら同じZIPになる（名前順、時刻はコミット時刻、権限固定）。
"""
import argparse
import hashlib
import io
import re
import sys
import time
import zipfile
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
TOP = "RomLogger/"
ALLOWED = {TOP + n for n in (
    "RomLogger.cmd", "README.txt", "BUILD-INFO.txt", "rrbridge.jar", "romlogger-app.jar", "sqlite-jdbc.jar",
    "licenses/NOTICE.txt", "licenses/GPL-2.0.txt",
    "licenses/LICENSE-sqlite-jdbc.txt", "licenses/LICENSE-sqlite-jdbc-zentus.txt")}
# 試験用クラス（w1test、*Test）や RomRaider のクラスが混ざらないよう、パッケージまで指定する
OWN_JARS = {"rrbridge.jar": r"net/neristal/rrbridge/(common/)?", "romlogger-app.jar": r"net/neristal/rrbridge/(app/|app/remote/|common/)"}
JAVA8 = 52


def sha256(data):
    return hashlib.sha256(data).hexdigest()


def pinned_sqlite():
    for line in (ROOT / "lib/test-dependencies.sha256").read_text().splitlines():
        digest, name = line.split()
        if name == "lib/sqlite-jdbc.jar":
            return digest
    raise SystemExit("PACK_FAIL sqlite pin missing")


def write_zip(entries, epoch):
    """entries: [(name, bytes)]。順序はそのまま使う。"""
    out = io.BytesIO()
    stamp = time.gmtime(max(epoch, 315532800))[:6]
    with zipfile.ZipFile(out, "w", zipfile.ZIP_DEFLATED, compresslevel=9) as z:
        for name, data in entries:
            info = zipfile.ZipInfo(name, stamp)
            info.compress_type = zipfile.ZIP_DEFLATED
            info.create_system = 0
            z.writestr(info, data)
    return out.getvalue()


def normalized_jar(path, epoch):
    with zipfile.ZipFile(path) as z:
        names = sorted((n for n in z.namelist() if not n.endswith("/")), key=lambda n: (n != "META-INF/MANIFEST.MF", n))
        return write_zip([(n, z.read(n)) for n in names], epoch)


def check(data):
    problems = []
    with zipfile.ZipFile(io.BytesIO(data)) as z:
        names = z.namelist()
        if len(names) != len(set(names)):
            problems.append("duplicate entry")
        problems += ["not allowed: " + n for n in sorted(set(names) - ALLOWED)]
        problems += ["missing: " + n for n in sorted(ALLOWED - set(names))]
        for jar, prefix in OWN_JARS.items():
            if TOP + jar not in names:
                continue
            with zipfile.ZipFile(io.BytesIO(z.read(TOP + jar))) as j:
                for n in j.namelist():
                    if n == "META-INF/MANIFEST.MF":
                        continue
                    if not re.fullmatch(prefix + r"[A-Za-z0-9_$]+\.class", n) or re.search(r"(Test|Fake|Stub)", n):
                        problems.append(f"{jar}: not allowed: {n}")
                        continue
                    b = j.read(n)
                    major = int.from_bytes(b[6:8], "big")
                    if b[:4] != b"\xca\xfe\xba\xbe" or major > JAVA8:
                        problems.append(f"{jar}: {n} bytecode {major} > {JAVA8}")
        if TOP + "sqlite-jdbc.jar" in names and sha256(z.read(TOP + "sqlite-jdbc.jar")) != pinned_sqlite():
            problems.append("sqlite-jdbc.jar differs from the pinned file")
        if TOP + "RomLogger.cmd" in names:
            cmd = z.read(TOP + "RomLogger.cmd")
            if not cmd.isascii() or cmd.count(b"\n") != cmd.count(b"\r\n"):
                problems.append("RomLogger.cmd must be ASCII with CRLF")
    return problems


def crlf(text):
    return text.replace("\r\n", "\n").replace("\n", "\r\n")


def build(a):
    sqlite = Path(a.sqlite).read_bytes()
    with zipfile.ZipFile(io.BytesIO(sqlite)) as z:
        meta = "META-INF/maven/org.xerial/sqlite-jdbc/"
        licence, zentus, manifest = z.read(meta + "LICENSE"), z.read(meta + "LICENSE.zentus"), z.read("META-INF/MANIFEST.MF")
    version = re.search(r"(?m)^Bundle-Version: (\S+)", manifest.decode()).group(1)
    agent, app = normalized_jar(a.agent, a.epoch), normalized_jar(a.app, a.epoch)
    info = f"""RomLogger for Windows
version: {a.version}
source: https://github.com/RomLogger-Project/RomLogger-Windows
commit: {a.sha}
commit-time: {time.strftime('%Y-%m-%dT%H:%M:%SZ', time.gmtime(a.epoch))}
built-with: {a.javac} (--release 8)

rrbridge.jar sha256: {sha256(agent)}
romlogger-app.jar sha256: {sha256(app)}
sqlite-jdbc.jar {version} (org.xerial:sqlite-jdbc) sha256: {sha256(sqlite)}

compiled against (not included): RomRaider {a.romraider}
"""
    readme = (ROOT / "packaging/README-user.txt").read_text(encoding="utf-8-sig")
    lic = ROOT / "packaging/licenses"
    files = {
        "RomLogger.cmd": crlf((ROOT / "packaging/RomLogger.cmd").read_text(encoding="ascii")).encode("ascii"),
        # 古いメモ帳でも文字化けしないように BOM を付ける
        "README.txt": crlf(readme).encode("utf-8-sig"),
        "BUILD-INFO.txt": crlf(info).encode("ascii"),
        "rrbridge.jar": agent, "romlogger-app.jar": app, "sqlite-jdbc.jar": sqlite,
        "licenses/NOTICE.txt": crlf((lic / "NOTICE.txt").read_text(encoding="ascii")).encode("ascii"),
        "licenses/GPL-2.0.txt": crlf((lic / "GPL-2.0.txt").read_text(encoding="utf-8")).encode("utf-8"),
        "licenses/LICENSE-sqlite-jdbc.txt": licence, "licenses/LICENSE-sqlite-jdbc-zentus.txt": zentus,
    }
    data = write_zip([(TOP + n, files[n]) for n in sorted(files)], a.epoch)
    problems = check(data)
    if problems:
        raise SystemExit("PACK_FAIL\n  " + "\n  ".join(problems))
    out = Path(a.out)
    out.mkdir(parents=True, exist_ok=True)
    for old in out.glob("romlogger-windows-w1-*.zip*"):
        old.unlink()
    target = out / f"romlogger-windows-w1-{a.sha.split('-')[0][:7]}.zip"
    target.write_bytes(data)
    Path(str(target) + ".sha256").write_bytes(f"{sha256(data)}  {target.name}\n".encode())
    print(f"PACK_OK {target} {len(data)} bytes sha256={sha256(data)}")


def main():
    ap = argparse.ArgumentParser()
    sub = ap.add_subparsers(dest="cmd", required=True)
    b = sub.add_parser("build")
    for n in ("out", "sha", "version", "agent", "app", "sqlite", "romraider", "javac"):
        b.add_argument("--" + n, required=True)
    b.add_argument("--epoch", type=int, required=True)
    c = sub.add_parser("check")
    c.add_argument("zip")
    a = ap.parse_args()
    if a.cmd == "build":
        build(a)
    else:
        problems = check(Path(a.zip).read_bytes())
        print("PACK_CHECK_OK" if not problems else "PACK_FAIL\n  " + "\n  ".join(problems))
        sys.exit(bool(problems))


if __name__ == "__main__":
    main()
