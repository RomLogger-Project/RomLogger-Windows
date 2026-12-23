#!/usr/bin/env python3
"""製品Server（実物）＋実アプリ＋模擬ECUのRomRaider を loopback だけで通す結合試験。合成データのみ。

scripts/product/test-e2e.sh から起動する。必要な環境変数:
  DATABASE_URL           127.0.0.1／localhost で、名前が _w1e2e で終わる使い捨てDB
  ROMLOGGER_SERVER_PATH  固定コミットの RomRaiderServer
  W1_RESULT              結果JSONの出力先（省略可）
"""
import json
import os
import re
import secrets
import shutil
import signal
import socket
import statistics
import subprocess
import sys
import tempfile
import time
import urllib.error
import urllib.request
from datetime import datetime, timezone
from pathlib import Path
from urllib.parse import unquote, urlsplit, parse_qsl

ROOT = Path(__file__).resolve().parents[2]
PLAN_SAMPLES = max(5, int(os.environ.get("W1_PLAN_SAMPLES", "6")))
LIMIT_SECONDS = 10.0


def guard(url):
    """loopback の使い捨てDBだけを許す。クエリ引数は host 等を上書きできるので全部拒否する。"""
    try:
        u = urlsplit(url)
        ok = (u.scheme == "postgresql" and u.hostname in ("127.0.0.1", "localhost")
              and not parse_qsl(u.query, keep_blank_values=True) and not u.query and not u.fragment
              and u.netloc.count("@") <= 1 and "," not in u.netloc
              and unquote(u.path) == u.path and u.path[1:].endswith("_w1e2e") and "/" not in u.path[1:])
    except ValueError:
        ok = False
    if not ok:
        raise SystemExit("W1E2E_REFUSED: DATABASE_URL must be loopback and its database name must end in _w1e2e")
    for name in os.environ:
        if name.startswith("PG"):
            raise SystemExit("W1E2E_REFUSED: unset libpq variable " + name)
    return url


def free_port():
    with socket.socket() as s:
        s.bind(("127.0.0.1", 0))
        return s.getsockname()[1]


def wait(what, seconds, probe, every=0.2):
    end = time.monotonic() + seconds
    last = None
    while time.monotonic() < end:
        last = probe()
        if last:
            return last
        time.sleep(every)
    raise AssertionError(f"timeout ({seconds}s): {what}")


class Results:
    def __init__(self):
        self.rows, self.data = [], {}

    def ok(self, name, detail):
        self.rows.append((name, "PASS", detail))
        print(f"[PASS] {name}: {detail}", flush=True)

    def save(self, error=None):
        if error:
            self.rows.append(("aborted", "FAIL", error))
        out = {"result": "FAIL" if error else "PASS", "synthetic": True,
               "finished_at": datetime.now(timezone.utc).isoformat(),
               "steps": [dict(zip(("step", "result", "detail"), r)) for r in self.rows], **self.data}
        print("\n" + "\n".join(f"{r[1]:4} | {r[0]:<34} | {r[2]}" for r in self.rows))
        if os.environ.get("W1_RESULT"):
            Path(os.environ["W1_RESULT"]).write_text(json.dumps(out, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")


class Server:
    def __init__(self, path, url, log):
        self.path, self.log, self.port, self.proc = path, log, free_port(), None
        self.origin = f"http://127.0.0.1:{self.port}"
        self.batches = Path(log.name).parent.parent / "batch-encodings.txt"
        self.env = {k: v for k, v in os.environ.items() if not k.startswith("ROMLOGGER_")}
        self.env.update(DATABASE_URL=url, PYTHONDONTWRITEBYTECODE="1", PYTHONUTF8="1", W1_BATCH_LOG=str(self.batches),
                        ROMLOGGER_ENROLLMENT_SECRET=secrets.token_urlsafe(48), ROMLOGGER_ENROLLMENT_ALLOW_HTTP="true",
                        ROMLOGGER_ENABLE_COMMAND_CLAIM="true", ROMLOGGER_ENABLE_SIMULATED_PLAN_DELIVERY="true")

    def cli(self, module, *args):
        p = subprocess.run([sys.executable, "-m", module, *map(str, args)], cwd=self.path, env=self.env,
                           capture_output=True, text=True, timeout=60)
        if p.returncode:
            raise AssertionError(f"{module} {args[0] if args else ''} failed: {p.stderr[-600:]}")
        return p.stdout

    def json(self, module, *args):
        return json.loads(self.cli(module, *args))

    def plan(self, *args):
        return self.json("product_v1.measurement.cli", "--operator", "w1e2e", *args)

    def start(self):
        self.proc = subprocess.Popen([sys.executable, "-m", "uvicorn", "logged_api:app", "--app-dir", str(ROOT / "tests/w1"), "--host", "127.0.0.1",
                                      "--port", str(self.port), "--no-access-log"], cwd=self.path, env=self.env,
                                     stdout=self.log, stderr=subprocess.STDOUT)

        def up():
            assert self.proc.poll() is None, "Server exited"
            try:
                return self.get("/health")[0] == 200
            except OSError:
                return False
        wait("Server health", 30, up)

    def stop(self):
        if self.proc and self.proc.poll() is None:
            self.proc.terminate()
            self.proc.wait(15)
        self.proc = None

    def get(self, path, token=None):
        req = urllib.request.Request(self.origin + path, headers={"Authorization": "Bearer " + token} if token else {})
        opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))
        try:
            with opener.open(req, timeout=10) as r:
                return r.status, json.loads(r.read())
        except urllib.error.HTTPError as e:
            return e.code, {}


class RomRaider:
    """模擬ECUにつないだ本物の RomRaider Logger。操作は fake-ecu.jar の loopback 窓口から行う。"""
    def __init__(self, data, home, log):
        self.data, self.home, self.log, self.port, self.proc = data, home, log, free_port(), None

    def start(self):
        e = os.environ
        rr = Path(e["W1_RR_DIR"])
        arch = "windows/32" if os.name == "nt" else "linux/64"
        env = dict(e, JAVA_TOOL_OPTIONS=e.get("JAVA_TOOL_OPTIONS", ""))
        self.proc = subprocess.Popen([
            e.get("JAVA", "java"), f"-javaagent:{e['W1_FAKE_ECU_JAR']}={self.port}", f"-javaagent:{e['W1_AGENT_JAR']}",
            f"-Dromlogger.data={self.data}", "-Dromlogger.source=synthetic", f"-Duser.home={self.home}",
            f"-Djava.library.path=lib/{arch}", "-Xmx512M", "-jar", "RomRaider.jar", "-logger"],
            cwd=rr, env=env, stdout=self.log, stderr=subprocess.STDOUT)

    def ask(self, path, **q):
        url = f"http://127.0.0.1:{self.port}{path}?" + "&".join(f"{k}={urllib.request.quote(str(v))}" for k, v in q.items())
        opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))
        try:
            with opener.open(url, timeout=20) as r:
                return r.read().decode()
        except OSError:
            assert self.proc.poll() is None, "RomRaider exited"
            return None

    def agent(self):
        """エージェントの GET /v1/status"""
        port = props(self.data / "config.properties")["agent.port"]
        req = urllib.request.Request(f"http://127.0.0.1:{port}/v1/status", headers={
            "Authorization": "Bearer " + (self.data / "control.token").read_text().strip()})
        try:
            with urllib.request.build_opener(urllib.request.ProxyHandler({})).open(req, timeout=5) as r:
                return json.loads(r.read())
        except OSError:
            return {}

    def stop(self):
        if self.proc and self.proc.poll() is None:
            self.ask("/exit")
            try:
                self.proc.wait(15)
            except subprocess.TimeoutExpired:
                self.proc.kill()
                self.proc.wait()


class App:
    def __init__(self, data, log):
        self.data, self.log, self.proc = data, log, None
        self.cmd = [os.environ.get("JAVA", "java"), "-Dfile.encoding=UTF-8", "-Dstdout.encoding=UTF-8",
                    f"-Dromlogger.data={data}", "-jar", os.environ["W1_APP_JAR"]]

    def pair(self, url, code):
        p = subprocess.run(self.cmd + ["pair"], input=f"{url}\n{code}\n", capture_output=True, encoding="utf-8", timeout=60)
        assert code not in p.stdout + p.stderr, "pairing code was printed"
        assert p.returncode == 0, "pair failed: " + p.stderr[-300:]
        return self.binding()

    def pair_refused(self, url, code):
        p = subprocess.run(self.cmd + ["pair"], input=f"{url}\n{code}\n", capture_output=True, encoding="utf-8", timeout=60)
        assert p.returncode == 1 and code not in p.stdout + p.stderr
        return p.stderr

    def status(self):
        return subprocess.run(self.cmd + ["status"], capture_output=True, encoding="utf-8", timeout=60).stdout

    def start(self):
        self.proc = subprocess.Popen(self.cmd + ["run"], stdout=self.log, stderr=subprocess.STDOUT)

    def kill(self, sig=None):
        if self.proc and self.proc.poll() is None:
            self.proc.kill() if sig is None else self.proc.send_signal(sig)
            self.proc.wait(20)
        self.proc = None

    def binding(self):
        p = props(self.data / "binding.properties")
        return p["device_id"], p["vehicle_id"]

    def token(self, device):
        return (self.data / "bindings" / device / "credential").read_text().strip()  # 非Windowsは0600の平文


def props(path):
    out = {}
    for line in path.read_text(encoding="latin-1").splitlines():
        if line and line[0] not in "#!":
            k, _, v = line.partition("=")
            out[k] = re.sub(r"\\(?:u([0-9a-fA-F]{4})|(.))", lambda m: chr(int(m[1], 16)) if m[1] else m[2], v)
    return out


class Journal:
    """RLP1 の原本。確定した行だけを読む。"""
    def __init__(self, data, device):
        self.dir = data / "bindings" / device / "journal"

    def rows(self):
        out = []
        for f in sorted(self.dir.glob("*.rlp")) if self.dir.is_dir() else []:
            for line in f.read_bytes().split(b"\n")[:-1]:
                c = line.decode("utf-8").split("\t")
                if c[0] == "R":
                    out.append({"run": f.stem, "id": c[1], "kind": c[2], "segment": c[3], "seq": c[4], "profile": c[5]})
        return out

    def count(self):
        return len(self.rows())


class Flow:
    def __init__(self, url, server, app, rr, data, res):
        self.url, self.server, self.app, self.rr, self.data, self.res = url, server, app, rr, data, res

    def sql(self, query, *args):
        import psycopg
        with psycopg.connect(self.url) as db:
            return db.execute(query, args).fetchall()

    def server_rows(self, device):
        return {str(r[0]): r[1:] for r in self.sql(
            "SELECT record_id,kind,run_id::text,sequence,segment_id::text,profile_revision_id::text,source_kind,received_at "
            "FROM v1_records WHERE device_id=%s", device)}

    def verify_all_delivered(self, device, seconds=60):
        """今ある原本の全行が届くまで待ち、対応・連番・合成表示を照合する。"""
        want = Journal(self.data, device).rows()
        ids = {r["id"] for r in want}
        assert len(ids) == len(want), "record_id repeated in the journal"
        got = wait("all journal records on the Server", seconds,
                   lambda: (lambda g: g if ids <= set(g) else None)(self.server_rows(device)), 0.5)
        for r in want:
            g = got[r["id"]]
            assert g[0] == r["kind"] and g[1] == r["run"] and (g[2] is None or str(g[2]) == r["seq"]), "record content differs"
            assert g[5] in ("synthetic", "agent"), "synthetic data must not be stored as ecu"
        runs = {}
        for kind, run, seq, *_ in got.values():
            if kind == "observation":
                runs.setdefault(run, []).append(seq)
        for run, seqs in runs.items():
            assert sorted(seqs) == list(range(len(seqs))), f"sequence of run {run[:8]} is not contiguous"
        final = {r["id"] for r in Journal(self.data, device).rows()}
        assert set(got) <= final, "the Server holds records that are not in the journal"
        return len(want), sum(r["kind"] == "observation" for r in want)

    def growing(self, device, seconds, minimum=5):
        a = Journal(self.data, device).count()
        time.sleep(seconds)
        b = Journal(self.data, device).count()
        assert b - a >= minimum, f"recording did not continue ({a} -> {b})"
        return b - a

    def apply_plan(self, device, vehicle, params, purpose):
        """作成→承認→発行→適用確認。返り値は発行から新しい観測がServerに入るまでの秒数。"""
        before = [r for r in Journal(self.data, device).rows() if r["kind"] == "observation"][-1]
        draft = self.server.plan("draft", "--vehicle-id", vehicle, "--purpose", purpose, *sum((["--param", p] for p in params), []))
        pid = draft["plan_revision_id"]
        assert draft["validation"]["ok"], draft["validation"]
        shown = self.server.plan("show", "--plan-revision-id", pid)
        self.server.plan("approve", "--plan-revision-id", pid, "--confirm-hash", shown["confirm_hash"], "--accept-unverified")
        cmd = self.server.plan("issue", "--plan-revision-id", pid, "--device-id", device)["command_id"]
        issued = self.sql("SELECT issued_at FROM v1_command_requests WHERE command_id=%s", cmd)[0][0]

        def done():
            c = self.server.plan("show", "--plan-revision-id", pid)["commands"][0]["stages"]
            assert c["application"] not in ("failed", "rejected", "expired", "cancelled", "unknown"), f"plan ended as {c}"
            return c if c["application"] == "verified" and c["quality"]["state"] == "observed" else None
        wait("application=verified quality=observed", 60, done, 0.5)
        rows = self.sql("""SELECT r.run_id::text,r.segment_id::text,r.profile_revision_id::text,r.received_at,r.captured_at,p.payload
            FROM v1_records r JOIN v1_profile_revisions p USING (profile_revision_id)
            WHERE r.device_id=%s AND r.kind='observation' AND r.received_at>=%s AND r.segment_id<>%s
            ORDER BY r.sequence LIMIT 1""", device, issued, before["segment"])
        assert rows, "no observation in a new segment"
        run, segment, profile, received, captured, payload = rows[0]
        assert run == before["run"], "the run changed on plan apply"
        assert profile != before["profile"], "the profile revision did not change"
        assert {p["parameter_id"] for p in payload["parameters"]} == set(params), "the new segment has other parameters"
        return (received - issued).total_seconds(), (captured - issued).total_seconds()


def seed_config(data, port, **kv):
    data.mkdir(parents=True, exist_ok=True)
    (data / "config.properties").write_text("".join(f"{k}={v}\n" for k, v in {"agent.port": port, **kv}.items()), encoding="ascii")


def run_flow(f):
    s, app, rr, data, res = f.server, f.app, f.rr, f.data, f.res
    s.cli("product_v1.migrate", "upgrade")
    vehicle = s.json("product_v1.admin", "--vehicle-only", "--display-name", "W1合成車両")["vehicle_id"]
    issue = lambda: s.json("product_v1.enrollment", "issue", "--vehicle-id", vehicle)["pairing_code"]
    s.start()

    code = issue()
    device, bound = app.pair(s.origin, code)
    assert bound == vehicle
    assert s.json("product_v1.enrollment", "status", "--vehicle-id", vehicle)["codes"][0]["device_id"] == device
    f.secrets += [code, app.token(device)]
    res.ok("pairing", "code consumed, device bound to the vehicle")

    app.start()
    with socket.socket() as probe:
        assert probe.connect_ex(("127.0.0.1", 23272)), "another RomRaider is running (port 23272); close it first"
    rr.start()
    wait("RomRaider Logger window", 90, lambda: rr.ask("/ecu", mode="normal"))
    first = os.environ["W1_PARAMS"].split(",")
    wait("start logging", 60, lambda: rr.ask("/logging", on="true") == "ok", 1)
    # 最初の接続でECU IDが分かると RomRaider は定義を読み直して選択を消すので、その後に選ぶ
    wait("ECU ID", 60, lambda: rr.agent().get("ecu_id"), 1)

    def chosen():
        for p in first[:2]:
            rr.ask("/select", id=p, on="true")
        time.sleep(1.5)
        return {x["id"] for x in rr.agent().get("selected", [])} == set(first[:2])
    wait("selection", 60, chosen, 1)
    wait("first observations on the Server", 60, lambda: len(f.server_rows(device)) >= 20)
    n, obs = f.verify_all_delivered(device)
    status, recent = s.get("/api/agent/v1/telemetry/recent?limit=20", app.token(device))
    known = {r["id"] for r in Journal(data, device).rows()}
    assert status == 200 and recent["returned"] == 20
    assert all(r["record_id"] in known and r["source_kind"] == "synthetic" and r["values"] for r in recent["rows"])
    res.ok("record and deliver", f"{n} records, {obs} observations, API and SQL match the journal")

    s.stop()
    grown = f.growing(device, 12)
    s.start()
    n, obs = f.verify_all_delivered(device, 150)
    res.ok("Server outage", f"{grown} records written while down; all {n} delivered once, sequence contiguous")

    s.stop()
    f.growing(device, 4)
    app.kill()
    grown = f.growing(device, 5)
    s.start()
    app.start()
    n, obs = f.verify_all_delivered(device, 150)
    res.ok("app kill -9 with unsent data", f"{grown} records written without the app; all {n} delivered once")

    s.plan("simulated-device", "--device-id", device, "--on")
    wait("capability snapshot", 90, lambda: any(p["sensor_kind"] == "ecu" for p in s.plan("list-parameters", "--vehicle-id", vehicle)["parameters"]), 1)
    server_s, record_s = [], []
    for i in range(PLAN_SAMPLES):
        a, b = f.apply_plan(device, vehicle, first[:3] if i % 2 == 0 else first[:2], f"w1e2e {i + 1}")
        server_s.append(a)
        record_s.append(b)
    stat = lambda v: {"min": round(min(v), 2), "median": round(statistics.median(v), 2), "max": round(max(v), 2)}
    res.data["plan_latency_seconds"] = {"samples": PLAN_SAMPLES, "issue_to_server_receipt": stat(server_s), "issue_to_first_captured": stat(record_s),
                                        "conditions": "loopback, fake ECU 40 ms per poll, 2-3 parameters, synthetic"}
    assert max(server_s) <= LIMIT_SECONDS, f"slower than {LIMIT_SECONDS}s: {server_s}"
    n, obs = f.verify_all_delivered(device)
    res.ok(f"{PLAN_SAMPLES} plans in a row", "verified+observed, same run, new segment; issue->Server "
           + "/".join(f"{x:.2f}" for x in stat(server_s).values()) + " s (min/median/max)")

    s.json("product_v1.credentials", "revoke", "--device-id", device)
    assert s.get("/api/agent/v1/telemetry/recent", app.token(device))[0] == 401
    wait("the app stops sending and asks for a new registration", 60, lambda: "（401）" in (data / "logs" / "app.log").read_text(encoding="utf-8"))
    held = len(f.server_rows(device))
    grown = f.growing(device, 6)
    assert len(f.server_rows(device)) == held, "records were accepted after revocation"
    res.ok("revoked credential", f"sending stopped, {grown} records still written locally")

    app.kill(signal.SIGTERM)
    code = issue()
    # The UI refuses to pair again while logging, so data of one car cannot start under another.
    refused = app.pair_refused(s.origin, code)
    assert "計測中は登録し直せません" in refused, refused
    rr.ask("/logging", on="false")
    time.sleep(2)
    device2, bound2 = app.pair(s.origin, code)
    rr.ask("/logging", on="true")
    assert device2 != device and bound2 == vehicle
    f.secrets += [code, app.token(device2)]
    app.start()
    wait("observations of the new device", 60, lambda: len(f.server_rows(device2)) >= 20)
    f.verify_all_delivered(device2)
    old_ids = {r["id"] for r in Journal(data, device).rows()}
    unsent = old_ids - set(f.server_rows(device))
    assert unsent and not unsent & set(f.server_rows(device2)), "old unsent data was mixed into the new device"
    assert len(f.server_rows(device)) == held
    assert not {r["run"] for r in Journal(data, device2).rows()} & {r["run"] for r in Journal(data, device).rows()}, "a run spans two devices"
    res.ok("pair again", f"new device and new run; {len(unsent)} old unsent records stay on the PC and are not sent")

    rr.ask("/logging", on="false")
    time.sleep(2)
    made = subprocess.run(app.cmd + ["testdata"], capture_output=True, encoding="utf-8", timeout=60)
    assert made.returncode == 0, made.stderr
    run = re.search(r"run ([0-9a-f-]{36})", made.stdout).group(1)
    wait("test data", 60, lambda: sum(r["run"] == run for r in Journal(data, device2).rows()) >= 102)
    n, obs = f.verify_all_delivered(device2)
    res.ok("final reconciliation", f"{n} records of the new device, {obs} observations")

    # Records above were compared with the journal, so the compressed batches were stored unchanged.
    sent = s.batches.read_text(encoding="utf-8").split()
    assert sent[0] == "-" and sent[-1] == "gzip" and set(sent) == {"-", "gzip"}, f"unexpected encodings: {sent[:3]}..{sent[-3:]}"
    res.ok("gzip after the Server announces it", f"{sent.count('gzip')} of {len(sent)} batches compressed; the first one was not")


def main():
    url = guard(os.environ.get("DATABASE_URL", ""))
    if sys.argv[1:] == ["--guard-only"]:
        print("W1E2E_GUARD_OK")
        return
    work = Path(tempfile.mkdtemp(prefix="w1e2e-"))
    data, home, logs = work / "data", work / "home", work / "logs"
    logs.mkdir()
    res = Results()
    files = {n: open(logs / f"{n}.log", "ab") for n in ("server", "app", "romraider")}
    server = Server(os.environ["ROMLOGGER_SERVER_PATH"], url, files["server"])
    seed_config(data, free_port(), **{"remote.enabled": "true"})
    shutil.copytree(os.environ["W1_RR_HOME"], home)
    app, rr = App(data, files["app"]), RomRaider(data, home, files["romraider"])
    f = Flow(url, server, app, rr, data, res)
    f.secrets = []
    error = None
    try:
        run_flow(f)
        rr.stop()
        app.kill()
        text = b"".join(p.read_bytes() for d in (logs, data / "logs") for p in d.rglob("*") if p.is_file())
        token = (data / "control.token").read_text().strip()
        assert not any(x.encode() in text for x in f.secrets + [token]), "a secret was written to a log"
        res.ok("secrets", "no token, pairing code or control token in any log")
    except (AssertionError, subprocess.SubprocessError, OSError, KeyError) as e:
        error = f"{type(e).__name__}: {e}"
    finally:
        rr.stop()
        app.kill()
        server.stop()
        for h in files.values():
            h.close()
    if error:
        for p in sorted(logs.glob("*.log")) + sorted((data / "logs").glob("*")):
            print(f"--- {p.name}")
            text = p.read_text(encoding="utf-8", errors="replace")
            for x in f.secrets:
                text = text.replace(x, "***")
            print("\n".join([x for x in text.splitlines() if not x.startswith("\tat ")][-30:]))
    res.save(error)
    if not os.environ.get("W1_KEEP"):
        shutil.rmtree(work, ignore_errors=True)
    else:
        print("kept", work)
    sys.exit(bool(error))


if __name__ == "__main__":
    main()
