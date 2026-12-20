"""Stage 3 acceptance checks on a private stack with a disposable clock fixture."""
import argparse
from datetime import datetime
from pathlib import Path
from tempfile import TemporaryDirectory
import uuid

from recovery import BODY, ROOT, Stack, parallel, wait_for


def verify(s):
    def sql(statement):
        return s.compose("exec","-T","db","psql","-U","postgres","-d","hub","-At",
                         "-v","ON_ERROR_STOP=1","-c",statement).strip()

    def queue(scope):
        return s.request("/api/register?scope="+scope)

    def postpone(op, minutes, expected=200, reason="Согласование с сервисом", revision=None):
        if revision is None:
            revision = s.task(op)["revision"]
        return s.request(f"/api/tasks/{op}/defer",dict(minutes=minutes,reason=reason,
                         revision=revision),status=expected)

    s.configure(offline=True)
    ids = [s.create() for _ in range(5)]
    a,b,c,d,e = ids
    s.request("/api/register?scope=active", status=403)
    postpone(a,5,403,revision=0)
    s.request("/api/tasks/"+a+"/retry",{},status=403)
    s.login("operator")
    s.request("/api/tasks",BODY,uuid.uuid4(),status=403)
    s.request("/api/tasks/"+a+"/defer",{"minutes":5,"reason":"Проверка","revision":0},status=409)
    wait_for("first failure",lambda: all(s.task(op)["failures"]>=1 for op in ids))
    assert queue("active")["total"]==0
    # Expedite the retry timer to exercise real HTTP failures without sleeping minutes.
    for count in (2,3):
        for op in ids[:4]:
            s.request("/api/tasks/"+op+"/retry",{})
        wait_for("failures",lambda: all(s.task(op)["failures"]>=count for op in ids[:4]))
        assert queue("active")["total"]==(4 if count==3 else 0)
    sql(f"update tasks set created_at=now()-interval '4 min', failures=0, next_at=now()+interval '10 min' where id='{e}'")
    assert s.task(e)["problem"] is None
    sql(f"update tasks set created_at=now()-interval '5 min' where id='{e}'")
    assert s.task(e)["problem"]=="WAITING"
    assert queue("active")["total"]==5
    postpone(a,5,400,"  ")
    postpone(a,6,400)
    for op,minutes in zip(ids,[5,15,30,60,5]):
        postpone(op,minutes)
        task = s.task(op)
        event = next(evt for evt in task["events"] if evt["kind"]=="DEFERRED")
        assert event["actor"]=="operator" and event["note"] and event["deadline"]==task["deferred_until"]
        delta=datetime.fromisoformat(event["deadline"])-datetime.fromisoformat(event["at"])
        assert abs(delta.total_seconds()-minutes*60)<2
    assert queue("active")["total"]==0 and queue("deferred")["total"]==5
    s.request("/api/tasks/"+a+"/retry",{})
    wait_for("failure during deferral",lambda: s.task(a)["failures"]>=4)
    assert s.task(a)["deferred"]
    # Reopen by moving just the deadline in this isolated DB.
    sql(f"update tasks set deferred_until=now()-interval '1 second' where id='{a}'")
    assert queue("active")["total"]==1
    postpone(a,15,409,revision=0)
    revision=s.task(a)["revision"]
    def compete(i):
        from urllib.error import HTTPError
        try:
            postpone(a,15,revision=revision)
            return 200
        except HTTPError as exc:
            return exc.code
    assert sorted(parallel(2,compete))==[200,409]
    print("PASS 3 failures, 5 minutes, 5/15/30/60, mandatory reason, expiry and competing operators",flush=True)
    s.compose("restart","hub")
    s.ready()
    assert "defer_reason" not in s.task(a)
    assert all("note" not in ev for ev in s.task(a)["events"])
    s.login("operator")
    assert queue("deferred")["total"]==5
    s.configure()
    for op in ids:
        s.request("/api/tasks/"+op+"/retry",{})
    wait_for("resolved while deferred",lambda: all(s.task(op)["status"]=="ISSUED" for op in ids))
    assert queue("deferred")["total"]==0 and queue("active")["total"]==0
    assert all(s.task(op)["deferred_until"] is None for op in ids)
    postpone(b,5,409)
    print("PASS deferrals survive restart, confirmed releases close problems",flush=True)

    s.login("anna")
    rejected=s.request("/api/tasks",dict(BODY,content="[УТОЧНИТЬ]"),uuid.uuid4())["id"]
    wait_for("permanent rejection",lambda:s.task(rejected)["status"]=="REJECTED")
    assert s.task(rejected)["next_at"] is None and s.evidence(rejected)[0]["executions"]==0
    s.login("ivan")
    s.request("/api/tasks/"+rejected,status=404)
    s.request("/api/tasks",BODY,uuid.uuid4(),status=404,correction=rejected)
    assert queue("all")["total"]==0
    s.login("anna")
    keys = [uuid.uuid4() for _ in range(8)]
    def replace_once(i):
        from urllib.error import HTTPError
        try:
            return s.request("/api/tasks",BODY,keys[i],correction=rejected)["id"]
        except HTTPError as exc:
            if exc.code != 409:
                raise
            return None
    results = parallel(len(keys),replace_once)
    fixed, = [r for r in results if r]
    key = keys[results.index(fixed)]
    lookup = "/api/submissions/" + str(key)
    assert s.request(lookup)["id"] == fixed
    assert len(s.task(rejected)["corrections"]) == 1
    s.login("ivan")
    s.request(lookup,status=404)
    s.login("anna")
    print("PASS one of eight corrections, owner-only pending lookup",flush=True)
    assert s.request("/api/tasks",BODY,key,correction=rejected)["id"]==fixed
    s.request("/api/tasks",BODY,key,status=409)
    assert s.task(fixed)["correction_of"]==rejected
    assert s.task(rejected)["corrections"][0]["id"]==fixed
    wait_for("linked correction",lambda:s.task(fixed)["document_number"])
    s.login("operator")
    s.request(lookup,status=403)
    assert s.request("/api/tasks/"+rejected+"/retry",{})["outcome"]=="REJECTED"
    assert s.task(rejected)["events"][-1]["kind"] == "MANUAL_REJECTED"
    assert s.task(fixed)["content"] is None and s.evidence(rejected)[0]["executions"]==0
    assert queue("all&q="+rejected)["rows"][0]["corrected"]
    s.check(fixed)
    print("PASS rejection with zero executions, owner-only linked correction and role isolation",flush=True)

    s.login("anna")
    refusal = dict(BODY, content="[УТОЧНИТЬ]")
    parent = s.request("/api/tasks",refusal,uuid.uuid4())["id"]
    wait_for("first refusal", lambda: s.task(parent)["status"]=="REJECTED")
    child = s.request("/api/tasks",refusal,uuid.uuid4(),correction=parent)["id"]
    wait_for("second refusal", lambda: s.task(child)["status"]=="REJECTED")
    s.request("/api/tasks",BODY,uuid.uuid4(),correction=parent,status=409)
    end = s.request("/api/tasks",BODY,uuid.uuid4(),correction=child)["id"]
    wait_for("correction chain", lambda: s.task(end)["status"]=="ISSUED")
    s.check(end)
    s.login("operator")
    actual = s.evidence(fixed)[0]
    wrong = dict(operationId=fixed,version=2,number=990001,
                 issuedAt="2024-01-02T03:04:05Z",eventId=str(uuid.uuid4()))
    s.request("/internal/results",wrong,service=True)
    wait_for("automatic reconciliation",lambda: not s.task(fixed)["discrepancy"])
    events = s.task(fixed)["events"]
    conflict, = [e for e in events if e["kind"]=="CONFLICT"]
    assert conflict["prior_number"] == actual["number"] and conflict["source"]=="CALLBACK"
    assert conflict["incoming_number"] == 990001 and conflict["incoming_event"]==wrong["eventId"]
    assert any(e["kind"]=="RECONCILED" and e["source"]=="CHECK" for e in events)
    s.login("anna")
    assert all("incoming_number" not in e for e in s.task(fixed)["events"])
    s.login("operator")
    print("PASS correction chain, conflict evidence, resolution and privacy",flush=True)

    def broken():
        s.request("/demo/replay/"+fixed+"?broken=true",{},issuer=True,service=True)
    broken()
    assert s.task(fixed)["problem"]=="UNREADABLE"
    due = s.task(fixed)["next_at"]
    postpone(fixed,30)
    broken()
    assert s.task(fixed)["next_at"] == due
    assert not s.task(fixed)["deferred"] and queue("active")["total"]==1
    assert sql(f"select count(*) from unreadable_messages where task_id='{fixed}'")=="2"
    s.request("/api/tasks/"+fixed+"/retry",{})
    wait_for("repair",lambda: not s.task(fixed)["problem"])
    s.check(fixed)
    s.login("anna")
    s.request("/demo/simulation",{"brokenNotification":True},issuer=True,service=True,method="PUT")
    corrupted=s.create()
    s.login("operator")
    wait_for("new unreadable",lambda:s.task(corrupted)["problem"]=="UNREADABLE")
    s.configure()
    assert s.task(corrupted)["document_number"] is None
    wait_for("automatic reconciliation",lambda:s.task(corrupted)["document_number"])
    s.check(corrupted)
    assert sum(ev["kind"]=="SEND" for ev in s.task(corrupted)["events"])==1
    print("PASS malformed callback retained, escalation cancels deferral, GET recovers without second PUT",flush=True)

    # Deliver late historical results through the real inbound endpoint around midnight UTC.
    s.configure(offline=True)
    day1="2025-01-31"
    day2="2025-02-01"
    for index,(owner,stamp) in enumerate([("anna",day1+"T23:59:59.999999Z"),
                                         ("anna",day2+"T00:00:00Z"),("ivan",day2+"T01:00:00Z")]):
        s.login(owner)
        task=s.create()
        payload=dict(operationId=task,version=2,number=99000+index,issuedAt=stamp,eventId=str(uuid.uuid4()))
        for _ in range(2):
            s.request("/internal/results",payload,service=True)
    for user,expected in [("anna",[1,1]),("ivan",[0,1]),("operator",[1,2])]:
        s.login(user)
        for day,count in zip((day1,day2),expected):
            params=f"from={day}&to={day}"
            report=queue("report&"+params)
            assert report["total"]==len(report["rows"])==count
            assert len(s.request("/api/report?"+params))==count
            assert all("content" not in row for row in report["rows"])
    print("PASS UTC boundary, late duplicates and scoped report totals",flush=True)
    # Do not let a stale tab send a document on behalf of another profile.
    from urllib.request import Request
    from urllib.error import HTTPError
    s.login("ivan")
    try:
        s.http.open(Request(s.hub+"/api/tasks",data=b"{}",headers={
            "X-Hub":"1","X-Viewer":"anna","Content-Type":"application/json",
            "Idempotency-Key":str(uuid.uuid4())}),timeout=5)
        raise AssertionError("Unexpected author change")
    except HTTPError as exc:
        assert exc.code==401
    s.login("anna")
    for _ in range(21):
        s.create()
    first,second=queue("all"),queue("all&page=2")
    assert len(first["rows"])==20 and second["rows"]
    assert not {r["id"] for r in first["rows"]}.intersection(r["id"] for r in second["rows"])
    assert queue("all&q="+a)["matches"]==1
    print("PASS stale tab protection, server pagination and search beyond the first page",flush=True)


if __name__=="__main__":
    if not __debug__:
        raise SystemExit("Assertions must be enabled")
    cli=argparse.ArgumentParser()
    cli.add_argument("--jar",type=Path,default=ROOT/"target/hub.jar")
    args=cli.parse_args()
    with TemporaryDirectory(prefix="ih-workflows-") as tmp:
        stack=Stack(Path(tmp),args.jar)
        try:
            stack.start()
            verify(stack)
        finally:
            stack.compose("down","-v")
