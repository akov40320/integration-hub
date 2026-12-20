"""Timed loopback HTTP benchmark. Only runs against a new disposable Compose project."""

import argparse
import copy
import json
import tempfile
import time
import uuid
from http.client import HTTPException
from http.cookiejar import CookieJar
from pathlib import Path
from threading import Barrier
from urllib.request import HTTPCookieProcessor, build_opener

from load_checks import ACTIVE, ALL, REPORT, distribution, sql, verify
from recovery import ROOT, Stack, parallel


def seed(s):
    # Identical keys, numbers and UTC timestamps on both sides. No production DB access.
    data = """
        create temp table fixture as
        select md5('task'||i)::uuid id,md5('event'||i)::uuid event,
            i+1000 n,case when i%2=0 then 'anna' else 'ivan' end owner_id,
            'Act '||i title,repeat('test ',60) content,
            '2025-01-01 UTC'::timestamptz+i*interval '1 minute' ts
        from generate_series(1,5000) i;
    """
    sql(
        s,
        "issuer",
        data
        + """
        insert into operations(id,title,content,accepted_at)
            select id,title,content,ts from fixture;
        insert into documents(operation_id,number,issued_at) overriding system value
            select id,n,ts+interval '3 seconds' from fixture;
        select setval(pg_get_serial_sequence('documents','number'),6000);
        insert into execution_log(operation_id,executed_at) select operation_id,issued_at from documents;
        insert into notifications(event_id,operation_id,next_at,delivered_at,deliveries)
            select event,id,null,ts+interval '4 seconds',1 from fixture;
    """,
    )
    sql(
        s,
        "hub",
        data
        + """
        insert into tasks(id,owner_id,request_key,title,content,created_at,status,
                          next_action,next_at,external_version,document_number,issued_at)
            select id,owner_id,gen_random_uuid(),title,content,ts,'ISSUED',null,null,2,
                   n,ts+interval '3 seconds' from fixture;
        insert into received_results select event,id,n,ts+interval '3 seconds' from fixture;
        insert into history(task_id,kind,at,correlation_id)
            select id,kind,ts+idx*interval '1 second',case when idx=4 then event end
            from fixture cross join (values(0,'CREATED'),(1,'SEND'),(2,'ACCEPTED'),
                (4,'CALLBACK_APPLIED')) as h(idx,kind) order by idx;
    """,
    )
    for db in ("issuer", "hub"):
        sql(s, db, "create extension pg_stat_statements")
        sql(s, db, "vacuum analyze")


def clients(s, seconds):
    durations, errors, created = {}, [], {}
    barrier = Barrier(20, timeout=30)
    sessions = []
    for i in range(20):
        client = copy.copy(s)
        cookies = CookieJar()
        client.http = build_opener(HTTPCookieProcessor(cookies))
        user = "operator" if i >= 18 else ("anna", "ivan")[i % 2]
        client.login(user)
        assert client.request(ALL)["total"] == (5000 if i >= 18 else 2500)
        sessions.append((client, user, next(iter(cookies)).value))
    assert len({cookie for _, _, cookie in sessions}) == 20
    sql(s, "hub", "select pg_stat_statements_reset()")
    clock = time.perf_counter

    def worker(i):
        c, user, _ = sessions[i]
        op = i >= 18

        def call(label, *args):
            t = clock()
            try:
                result = c.request(*args)
            except (
                OSError,
                HTTPException,
                json.JSONDecodeError,
                AssertionError,
            ) as exc:
                errors.append([label, type(exc).__name__, getattr(exc, "code", None)])
                return None
            durations.setdefault(label, []).append((clock() - t) * 1000)
            return result

        barrier.wait()
        start = clock()
        tick = 0
        while clock() - start < seconds:
            phase = (tick + i) % 20
            if not op and phase == 0:
                record = call(
                    "create",
                    "/api/tasks",
                    {"title": "Load " + user, "content": user + " test" * 60},
                    uuid.uuid4(),
                )
                if record:
                    assert record["id"] not in created
                    created[record["id"]] = user
            if op and phase % 3 == 0:
                kind, path = "queue", ACTIVE
            elif phase % 5 == 2:
                kind, path = "report", REPORT
            else:
                kind, path = "register", ALL
            page = call(kind, path)
            if page and page["rows"]:
                row = page["rows"][0]
                if not op:
                    assert all(
                        r["title"] in ("Load " + user,)
                        or r["title"].startswith("Act ")
                        and int(r["title"][4:]) % 2 == i % 2
                        for r in page["rows"]
                    )
                if kind == "report":
                    assert all(r["status"] == "ISSUED" for r in page["rows"])
                url = "/api/tasks/" + row["id"]
                card = call("card", url)
                if card:
                    assert card["id"] == row["id"]
                    if op:
                        assert card.get("content") is None
                        if card["status"] in ("QUEUED", "ACCEPTED") and tick % 4 == 0:
                            call("retry", url + "/retry", {})
                    else:
                        assert card["content"].startswith(("test ", user + " "))
                        assert "defer_reason" not in card
            tick += 1
            if i == 0 and tick % 40 == 0:
                print(
                    "elapsed",
                    round(clock() - start, 1),
                    "created",
                    len(created),
                    "errors",
                    len(errors),
                    flush=True,
                )
            time.sleep(max(0, min(seconds, tick * 1.5) - (clock() - start)))
        return clock() - start

    elapsed = parallel(20, worker)
    stats = {
        "elapsed_s": round(max(elapsed), 2),
        "errors": errors,
        "http_ms": {k: distribution(v) for k, v in durations.items()},
        "requests": sum(map(len, durations.values())) + len(errors),
    }
    print(json.dumps(stats), flush=True)
    return stats, created


def run(seconds):
    with tempfile.TemporaryDirectory(prefix="ih-load-") as tmp:
        stack = Stack(Path(tmp), ROOT / "target/hub.jar")
        config = Path(tmp) / "compose.yaml"
        config.write_text(
            config.read_text(encoding="utf-8").replace(
                "image: postgres:16-alpine",
                "image: postgres:16-alpine\n    command: [postgres, -c, shared_preload_libraries=pg_stat_statements]",
            ),
            encoding="utf-8",
        )
        try:
            stack.start()
            seed(stack)
            print(
                "Ready",
                stack.name,
                "5000 rows, 20 sessions,",
                seconds,
                "seconds",
                flush=True,
            )
            stats, created = clients(stack, seconds)
            verify(stack, stats, created)
            print(json.dumps(stats, indent=2), flush=True)
            assert not stats["errors"]
        finally:
            stack.compose("down", "-v")


if __name__ == "__main__":
    if not __debug__:
        raise SystemExit("Assertions must be enabled")
    cli = argparse.ArgumentParser()
    cli.add_argument("--seconds", type=int, default=600)
    args = cli.parse_args()
    if args.seconds < 30:
        cli.error("Use at least 30 seconds")
    run(args.seconds)
