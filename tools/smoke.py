"""Check a running Compose stack. Writes two demo documents for Ivan."""
from concurrent.futures import ThreadPoolExecutor
from datetime import datetime, timezone
from http.cookiejar import CookieJar
from urllib.request import build_opener, HTTPCookieProcessor, Request
from urllib.error import HTTPError
import json
import time
import uuid


def client(user):
    http = build_opener(HTTPCookieProcessor(CookieJar()))

    def request(path, data=None, key=None, expected=200, port=18080):
        headers = {"Content-Type": "application/json", "X-Hub": "1"}
        if key:
            headers["Idempotency-Key"] = str(key)
        req = Request(f"http://127.0.0.1:{port}"+path,
                      json.dumps(data).encode() if data is not None else None, headers)
        try:
            with http.open(req, timeout=5) as response:
                assert response.status == expected, path
                return json.load(response)
        except HTTPError as exc:
            if exc.code != expected:
                raise
    request("/api/demo/"+user, {})
    return request


ivan, other, anna, operator = map(client, ["ivan","ivan","anna","operator"])
body = {"title":"Акт приёма оборудования","content":"Принято два монитора для переговорной."}
key = uuid.uuid4()
with ThreadPoolExecutor(2) as pool:
    first, repeat = pool.map(lambda who: who("/api/tasks",body,key)["id"],[ivan,other])
assert first == repeat
ivan("/api/tasks",dict(body,title="Изменение"),key,409)
second = ivan("/api/tasks",body,uuid.uuid4())["id"]
assert second != first
anna("/api/tasks/"+first,expected=404)
operator("/api/tasks",body,uuid.uuid4(),403)
day = datetime.now(timezone.utc).date().isoformat()
report = f"/api/report?from={day}&to={day}"
seen_accepted = set()
numbers = set()
for _ in range(120):
    for identifier in (first,second):
        row = ivan("/api/tasks/"+identifier)
        if row["status"] == "ACCEPTED":
            seen_accepted.add(identifier)
            assert not row["document_number"]
        if row["status"] == "ISSUED":
            numbers.add(row["document_number"])
    if len(numbers)==2:
        break
    time.sleep(.15)
assert seen_accepted == {first,second} and len(numbers)==2
for identifier in (first,second):
    task = ivan("/api/tasks/"+identifier)
    assert sum(e["kind"]=="CALLBACK_APPLIED" for e in task["events"])==1
    assert operator("/api/tasks/"+identifier)["content"] is None
    evidence, = ivan("/registry?id="+identifier,port=18081)
    assert evidence["executions"]==1 and evidence["number"]==task["document_number"]
    for who, count in [(anna,0),(ivan,1),(operator,1)]:
        assert sum(r["id"]==identifier for r in who(report))==count
    print(identifier,task["document_number"],"executions:",evidence["executions"])
print("PASS: duplicate, conflict, acceptance, callback, isolation, report and issuer registry")
