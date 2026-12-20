"""Destructive fault tests run only in a unique, disposable Compose project."""
from concurrent.futures import ThreadPoolExecutor
from http.cookiejar import CookieJar
from pathlib import Path
from tempfile import TemporaryDirectory
from threading import Barrier
from urllib.error import HTTPError, URLError
from urllib.request import build_opener, HTTPCookieProcessor, Request
import argparse
import json
import os
import secrets
import shutil
import subprocess
import time
import uuid

ROOT = Path(__file__).resolve().parents[1]
BODY = {"title": "Проверка доставки", "content": "Одно намерение — один выпуск."}


def wait_for(label, probe, limit=45):
    deadline = time.monotonic() + limit
    while time.monotonic() < deadline:
        try:
            value = probe()
            if value:
                return value
        except HTTPError:
            raise
        except (URLError, ConnectionError, TimeoutError):
            pass
        time.sleep(.25)
    raise AssertionError("Timeout: " + label)


def parallel(n, job):
    gate = Barrier(n)

    def start(index):
        gate.wait(10)
        return job(index)

    with ThreadPoolExecutor(n) as pool:
        return list(pool.map(start, range(n)))


class Stack:
    def __init__(self, path, jar):
        self.path = path
        self.name = "ihcheck" + secrets.token_hex(5)
        self.env = dict(os.environ)
        for key in ["HUB_DB", "DB_ADMIN", "ISSUER_DB", "SERVICE_TOKEN"]:
            self.env[key] = secrets.token_hex(32)
        config = (ROOT / "compose.yaml").read_text(encoding="utf-8")
        for port in ("18080", "18081"):
            config = config.replace(f"127.0.0.1:{port}:8080", "127.0.0.1::8080")
        (path / "compose.yaml").write_text(config, encoding="utf-8")
        (path / "target").mkdir()
        shutil.copyfile(jar, path / "target/hub.jar")
        shutil.copytree(ROOT / "infra", path / "infra")
        (path / "web/dist").mkdir(parents=True)
        self.http = build_opener(HTTPCookieProcessor(CookieJar()))

    def compose(self, *args):
        return subprocess.check_output(
            ["docker","compose","-f","compose.yaml","-p",self.name,*args],
            cwd=self.path, env=self.env, text=True, timeout=120).strip()

    def start(self):
        self.compose("up", "-d")
        self.ready()

    def ready(self):
        self.hub = "http://" + self.compose("port","hub","8080")
        self.issuer = "http://" + self.compose("port","issuer","8080")
        for url in [self.hub, self.issuer]:
            wait_for(url, lambda: self.http.open(url+"/health", timeout=2).read()==b"ok", 90)
        self.login("anna")

    def request(self, route, data=None, key=None, *, issuer=False, method=None,
                service=False, status=200, correction=None):
        headers = {"Content-Type":"application/json","X-Hub":"1"}
        if service:
            headers["Authorization"] = "Bearer " + self.env["SERVICE_TOKEN"]
        if key:
            headers["Idempotency-Key"] = str(key)
        if correction:
            headers["X-Correction-Of"] = str(correction)
        req = Request((self.issuer if issuer else self.hub) + route,
                      None if data is None else json.dumps(data).encode(),headers,method=method)
        try:
            with self.http.open(req, timeout=12) as res:
                assert res.status == status
                raw = res.read()
                return json.loads(raw) if raw else None
        except HTTPError as exc:
            if exc.code != status:
                raise

    def login(self, name):
        self.request("/api/demo/"+name, {})

    def configure(self, offline=False, lose=False, delay=0):
        self.request("/demo/simulation", {"offline":offline,"loseNextReply":lose,"delaySeconds":delay},
                     issuer=True, service=True, method="PUT")

    def create(self, key=None):
        return self.request("/api/tasks", BODY, key or uuid.uuid4())["id"]

    def task(self, op):
        return self.request("/api/tasks/"+op)

    def evidence(self, op):
        return self.request("/registry?id="+op, issuer=True)

    def replay(self, op, stale=False):
        self.request("/demo/replay/"+op+"?stale="+str(stale).lower(),{},issuer=True,service=True)

    def check(self, op):
        task = self.task(op)
        row, = self.evidence(op)
        assert row["executions"] == 1 and task["document_number"] == row["number"]
        assert task["status"]=="ISSUED" and not task["discrepancy"] and task["next_at"] is None
        day = row["issued_at"][:10]
        report = self.request(f"/api/report?from={day}&to={day}")
        assert sum(item["id"]==op for item in report)==1
        return row["number"]


def run(s):
    shared = uuid.uuid4()
    ids = parallel(20, lambda _: s.create(shared))
    assert len(set(ids))==1
    same = ids[0]
    s.request("/api/tasks",dict(BODY,title="Другой текст"),shared,status=409)
    separate = parallel(20, lambda _: s.create())
    assert len(set([same]+separate))==21
    wait_for("21 completed",lambda: len([r for r in s.request("/api/tasks") if r["status"]=="ISSUED"])==21)
    assert len(set(s.check(op) for op in [same]+separate))==21
    assert len(s.request("/registry",issuer=True))==21
    print("PASS 20 shared keys -> 1; 20 different -> 20; 21 unique numbers and report rows",flush=True)

    # Recreate the issuer's persistent state if the receiver committed but its ACK never arrived.
    wait_for("first acknowledgement",lambda: s.evidence(same)[0]["delivered_at"])
    op = uuid.UUID(same)
    s.compose("exec","-T","db","psql","-U","postgres","-d","issuer","-v","ON_ERROR_STOP=1",
              "-c", f"update notifications set delivered_at=null,next_at=now() where operation_id='{op}'")
    wait_for("second delivery",lambda: s.evidence(same)[0]["delivered_at"])
    assert s.evidence(same)[0]["deliveries"]>=2
    assert any(e["kind"]=="CALLBACK_IGNORED" for e in s.task(same)["events"])
    s.check(same)
    print("PASS restored pending notification -> redelivery acknowledged, one result",flush=True)

    # Race real PUTs at the issuer independently of the hub's scheduler.
    s.configure(offline=True)
    external = s.create()
    wait_for("queued external",lambda: s.task(external)["failures"]>=1)
    s.configure()
    def send(_):
        return s.request("/operations/"+external,BODY,issuer=True,service=True,method="PUT")
    assert all(r["operationId"]==external for r in parallel(20,send))
    wait_for("issuer unique execution",lambda: s.evidence(external)[0]["executions"]==1)
    assert send(0)["number"]==s.evidence(external)[0]["number"]
    wait_for("issuer callback",lambda: s.task(external)["document_number"])
    s.check(external)
    s.request("/operations/"+external,dict(BODY,title="Изменено"),issuer=True,
              service=True,method="PUT",status=409)
    print("PASS concurrent PUT x20 + replay -> one physical execution",flush=True)

    s.configure(offline=True)
    blocked = s.create()
    wait_for("temporary failure",lambda: s.task(blocked)["failures"]>=1)
    assert not s.evidence(blocked) and s.task(blocked)["document_number"] is None
    s.request("/api/tasks/"+blocked+"/retry",{},status=403)
    s.configure()
    wait_for("automatic recovery", lambda: s.task(blocked)["document_number"])
    s.check(blocked)
    kinds = [e["kind"] for e in s.task(blocked)["events"]]
    assert kinds.index("CHECK") < kinds.index("ABSENT") < kinds.index("SEND",kinds.index("ABSENT"))
    print("PASS offline -> automatic GET -> absence confirmed -> same operation resubmitted",flush=True)

    s.configure(lose=True,delay=42)
    lost = s.create()
    wait_for("timeout after commit",lambda: s.task(lost)["failures"]==1)
    before, = s.evidence(lost)
    assert before["executions"]==1 and before["delivered_at"] is None
    assert s.task(lost)["document_number"] is None
    s.configure(offline=True)
    print("External number",before["number"],"committed; hub has no result. Killing both processes.",flush=True)
    s.compose("kill","hub","issuer")
    s.compose("start","hub","issuer")
    s.ready()
    wait_for("automatic retry after crash",lambda: s.task(lost)["failures"]>=2)
    s.login("operator")
    s.configure()
    outcomes = parallel(8,lambda _: s.request("/api/tasks/"+lost+"/retry",{})["outcome"])
    wait_for("recovered through GET",lambda: s.task(lost)["document_number"])
    assert s.check(lost)==before["number"]
    assert s.request("/api/tasks/"+lost+"/retry",{})["outcome"]=="FINISHED"
    wait_for("pending notification after restart",lambda: s.evidence(lost)[0]["delivered_at"],65)
    parallel(5, lambda i: s.replay(lost,stale=i==4))
    kinds = [e["kind"] for e in s.task(lost)["events"]]
    assert kinds.count("SEND")==1 and "CHECK_APPLIED" in kinds
    assert kinds.count("CALLBACK_IGNORED")>=5 and "CALLBACK_STALE" in kinds
    assert s.check(lost)==before["number"]
    print("PASS lost response, crash, manual retries:",sorted(set(outcomes)),flush=True)
    print("PASS delayed callback + 4 duplicates + stale event -> 1 execution, 1 row",flush=True)
    print("History:", " ".join(kinds),flush=True)


if __name__ == "__main__":
    if not __debug__:
        raise SystemExit("Assertions must be enabled")
    cli = argparse.ArgumentParser()
    cli.add_argument("--jar",type=Path,default=ROOT/"target/hub.jar")
    args = cli.parse_args()
    with TemporaryDirectory(prefix="ih-recovery-") as tmp:
        stack = Stack(Path(tmp),args.jar)
        try:
            stack.start()
            run(stack)
        finally:
            stack.compose("down","-v")
