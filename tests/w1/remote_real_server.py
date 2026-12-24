#!/usr/bin/env python3
"""W1-D: 実際の RemotePlanClient を隔離した製品Server（使い捨てPostgreSQL 16、loopback、合成データ）につなぐ試験。

使い方: Server の requirements.txt を入れた Python で
  python tests/w1/remote_real_server.py --server-repo /path/to/RomRaiderServer [--plans 9]
自分で起動したものだけを止め、一時ディレクトリごと消す。ECU・本番Server には触れない。
"""
import argparse
import json
import os
import random
import shutil
import socket
import statistics
import subprocess
import sys
import tempfile
import threading
import time
from pathlib import Path
from uuid import uuid4

import psycopg

REPO = Path(__file__).resolve().parents[2]
ap = argparse.ArgumentParser()
ap.add_argument("--server-repo", type=Path, required=True)
ap.add_argument("--plans", type=int, default=9)
ap.add_argument("--pg-bin", default="/usr/lib/postgresql/16/bin")
args = ap.parse_args()


def free_port():
    with socket.socket() as s:
        s.bind(("127.0.0.1", 0))
        return s.getsockname()[1]


def until(what, test, seconds=30):
    end = time.monotonic() + seconds
    while time.monotonic() < end:
        value = test()
        if value:
            return value
        time.sleep(0.1)
    raise AssertionError("timeout: " + what)


class Device:
    """Java 側（クライアント＋模擬エージェント）の1プロセス"""

    def __init__(self, url, ids, work):
        cp = os.pathsep.join(str(REPO / p) for p in ("build/product-remote/main", "build/product-remote/test", "lib/sqlite-jdbc.jar"))
        self.events = []
        self.p = subprocess.Popen(["java", "-Dsun.net.httpserver.nodelay=true", "-cp", cp, "net.neristal.rrbridge.app.remote.RemoteRealServerMain",
                                   url, ids["device_id"], ids["vehicle_id"], str(work)], stdin=subprocess.PIPE, stdout=subprocess.PIPE, text=True)
        self.send(ids["device_token"])
        threading.Thread(target=self._read, daemon=True).start()

    def _read(self):
        for line in self.p.stdout:
            self.events.append(json.loads(line))

    def send(self, line):
        self.p.stdin.write(line + "\n")
        self.p.stdin.flush()

    def applies(self, command):
        return [e["at_ms"] for e in self.events if e["event"] == "apply" and e["command_id"] == command]

    def stop(self):
        self.p.kill()
        self.p.wait()


def main():
    root = Path(tempfile.mkdtemp(prefix="w1d-real-"))
    root.chmod(0o755)
    pg, work = root / "pg", root / "device"
    pg.mkdir(), work.mkdir()
    as_pg = []
    if os.geteuid() == 0:      # initdb は root を拒否する
        shutil.chown(pg, "postgres", "postgres")
        as_pg = ["runuser", "-u", "postgres", "--"]
    pg_port, api_port = free_port(), free_port()
    env = dict(os.environ, DATABASE_URL=f"postgresql://postgres@127.0.0.1:{pg_port}/postgres", PYTHONDONTWRITEBYTECODE="1",
               ROMLOGGER_ENABLE_COMMAND_CLAIM="true", ROMLOGGER_ENABLE_SIMULATED_PLAN_DELIVERY="true")
    api = device = None

    def py(*argv):
        r = subprocess.run([sys.executable, "-m", *argv], cwd=args.server_repo, env=env, capture_output=True, text=True)
        if r.returncode:
            raise AssertionError(f"{argv[:4]}: {r.stderr[-500:]}")
        return json.loads(r.stdout) if r.stdout.lstrip().startswith("{") else r.stdout

    def cli(*argv):
        return py("product_v1.measurement.cli", "--operator", "w1d-synthetic", *argv)

    def sql(query, *params):
        with psycopg.connect(env["DATABASE_URL"]) as db:
            return db.execute(query, params).fetchone() if query.startswith("SELECT") else db.execute(query, params)

    def approve(*params):
        d = cli("draft", "--vehicle-id", ids["vehicle_id"], "--purpose", "synthetic W1-D", *sum((["--param", p] for p in params), []))
        cli("approve", "--plan-revision-id", d["plan_revision_id"], "--confirm-hash", d["content_hash"][:12])
        return d["plan_revision_id"]

    def issue(plan):
        c = cli("issue", "--plan-revision-id", plan, "--device-id", ids["device_id"])["command_id"]
        return c, time.time() * 1000

    def state(command):
        return sql("SELECT status FROM v1_command_requests WHERE command_id=%s", command)[0]

    def http(method, path, body):
        import urllib.request
        req = urllib.request.Request(url + "/api/agent/v1" + path, json.dumps(dict(protocol_version=1, device_id=ids["device_id"], vehicle_id=ids["vehicle_id"], **body)).encode(),
                                     {"Authorization": "Bearer " + ids["device_token"], "Content-Type": "application/json"}, method=method)
        with urllib.request.build_opener(urllib.request.ProxyHandler({})).open(req, timeout=10) as r:
            return json.load(r)

    try:
        subprocess.run([*as_pg, f"{args.pg_bin}/initdb", "-D", str(pg / "data"), "-U", "postgres", "-A", "trust"], check=True, stdout=subprocess.DEVNULL, cwd=pg)
        subprocess.run([*as_pg, f"{args.pg_bin}/pg_ctl", "-D", str(pg / "data"), "-w", "-l", str(pg / "log"), "-o",
                        f"-p {pg_port} -c listen_addresses=127.0.0.1 -k {pg}", "start"], check=True, stdout=subprocess.DEVNULL, cwd=pg)
        py("product_v1.migrate", "upgrade")
        ids = py("product_v1.admin", "--display-name", "Synthetic W1-D")
        url = f"http://127.0.0.1:{api_port}"
        api = subprocess.Popen([sys.executable, "-m", "uvicorn", "product_v1.api:app", "--host", "127.0.0.1", "--port", str(api_port), "--log-level", "warning"],
                               cwd=args.server_repo, env=env)

        def up():
            with socket.socket() as s:
                return s.connect_ex(("127.0.0.1", api_port)) == 0
        until("uvicorn", up)
        http("PUT", "/capability-snapshots/" + str(uuid4()), {"logger_version": "synthetic", "definition_fingerprint": "synthetic-def",
             "observed_at": "2026-12-22T00:00:00Z", "parameters": [{"parameter_id": p, "name": p, "unit": u, "availability": "verified_readable"}
                                                                   for p, u in (("P8", "rpm"), ("P9", "km/h"), ("P13", "%"))]})
        cli("simulated-device", "--device-id", ids["device_id"], "--on")
        subprocess.run(["bash", str(REPO / "scripts/product/test-remote.sh"), "--compile-only"], check=True)

        # 1. 連続した計画
        device = Device(url, ids, work)
        until("first poll", lambda: device.events)
        since_cli, since_issue, report_ms = [], [], []
        for i in range(args.plans):
            plan = approve(*[("P8", "P9"), ("P13",), ("P8:10", "P13")][i % 3])
            time.sleep(random.uniform(0, 2))     # ポーリングの位相を散らす
            command, done = issue(plan)
            at = until("apply", lambda: device.applies(command))[0]
            since_cli.append(at - done)
            since_issue.append(at - sql("SELECT extract(epoch FROM issued_at)::float8*1000 FROM v1_command_requests WHERE command_id=%s", command)[0])
            until("verified", lambda: state(command) == "verified")
            report_ms.append(time.time() * 1000 - done)
            stages = until("observed", lambda: (lambda s: s if s["quality"]["state"] == "observed" else None)(
                cli("status", "--plan-revision-id", plan)["commands"][0]["stages"]), 15)
            assert len(device.applies(command)) == 1
            print(f"plan {i + 1}: application={stages['application']} quality={stages['quality']['state']} synthetic={stages['quality'].get('synthetic')}")
        for name, v in (("issue CLI finished -> apply received", since_cli), ("command issued_at -> apply received", since_issue),
                        ("issue CLI finished -> Server verified (fake agent takes 2 s)", report_ms)):
            print(f"{name}: min {min(v):.0f} / median {statistics.median(v):.0f} / max {max(v):.0f} ms (n={len(v)})")

        # 2. 失効した計画は届かない
        plan = approve("P8")
        device.stop()
        command, _ = issue(plan)
        cli("revoke", "--plan-revision-id", plan)
        device = Device(url, ids, work)
        time.sleep(3)
        assert state(command) == "cancelled" and not device.applies(command)
        print("revoked before delivery: not applied")

        # 3. claim の応答だけ失われた（端末は知らないが Server は leased）→ 同じ lease を受け取り直して1回だけ実行
        device.stop()
        command, _ = issue(approve("P9"))
        body = {"current_run_id": None, "observed_profile_revision_id": None, "last_command_id": None, "local_execution_records": []}
        http("POST", "/reconcile", dict(body, client_state_revision="lost-1", reported_at=time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime())))
        assert http("POST", "/commands/claim", {"client_state_revision": "lost-1", "applied_plan_revision_id": None})["status"] == "leased"
        again = http("POST", "/reconcile", dict(body, client_state_revision="lost-2", reported_at=time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime())))
        print("lost claim response: reconcile says", again["status"], again["reason"])
        time.sleep(1.1)
        device = Device(url, ids, work)
        until("redelivered verified", lambda: state(command) == "verified")
        assert len(device.applies(command)) == 1
        print("lost claim response: applied once, verified")

        # 4. 適用中に端末側が全部落ちた → unknown、再実行なし。人の確認と resolve-unknown の後に次が通る
        command, _ = issue(approve("P13"))
        until("apply", lambda: device.applies(command))
        device.stop()
        device = Device(url, ids, work)
        until("unknown", lambda: state(command) == "unknown")
        assert not device.applies(command)
        cli("resolve-unknown", "--command-id", command, "--as", "failed", "--reason", "synthetic check", "--device-state-checked")
        waiting, _ = issue(approve("P8"))
        time.sleep(3)
        assert state(waiting) == "queued"     # 端末の利用者がまだ確認していない
        device.send("ack " + command)
        until("next plan", lambda: state(waiting) == "verified")
        print("killed while applying: unknown, not re-run, next plan verified after both confirmations")

        # 5. suspend_ai_changes（発行CLIが無いので Server 自身の試験と同じ INSERT）
        command = str(uuid4())
        sql("""INSERT INTO v1_command_requests(command_id,vehicle_id,device_id,task_id,plan_revision_id,approval_scope_id,action,issued_at,expires_at)
               SELECT %s,vehicle_id,device_id,task_id,plan_revision_id,approval_scope_id,'suspend_ai_changes',now(),now()+interval '10 minutes'
               FROM v1_command_requests WHERE command_id=%s""", command, waiting)
        until("suspend verified", lambda: state(command) == "verified")
        after, _ = issue(approve("P9"))
        time.sleep(3)
        assert state(after) == "queued"
        device.send("enable")
        until("re-enabled", lambda: state(after) == "verified")
        print("suspend: verified, no delivery until re-enabled")
        print("remote_real_server PASS")
    finally:
        if device:
            device.stop()
        if api:
            api.terminate()
            api.wait(10)
        if (pg / "data" / "postmaster.pid").exists():
            subprocess.run([*as_pg, f"{args.pg_bin}/pg_ctl", "-D", str(pg / "data"), "-m", "immediate", "-w", "stop"], check=False, stdout=subprocess.DEVNULL, cwd=pg)
        shutil.rmtree(root)


main()
