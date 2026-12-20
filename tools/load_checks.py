"""Independent post-run checks on the two disposable databases."""

import json
import math
import time
import uuid

from recovery import parallel, wait_for


def sql(s, db, query):
    return s.compose(
        "exec",
        "-T",
        "db",
        "psql",
        "-U",
        "postgres",
        "-d",
        db,
        "-At",
        "-v",
        "ON_ERROR_STOP=1",
        "-c",
        query,
    )


REPORT = "/api/register?scope=report&from=2025-01-01&to=2099-12-31"
ALL = "/api/register?scope=all"
ACTIVE = "/api/register?scope=active"


def distribution(values):
    ordered = sorted(values)

    def percentile(p):
        return round(ordered[math.ceil(p * len(values)) - 1], 2)

    return {
        "n": len(values),
        "p50": percentile(0.5),
        "p95": percentile(0.95),
        "p99": percentile(0.99),
        "maximum": percentile(1),
    }


def database_profile(s):
    return json.loads(
        sql(
            s,
            "hub",
            r"""
        select json_agg(profile) from (
            select datname, calls, round(total_exec_time::numeric,2) total_ms,
                round(mean_exec_time::numeric,3) mean_ms,
                round(max_exec_time::numeric,3) max_ms,
                shared_blks_hit,shared_blks_read,temp_blks_written,
                regexp_replace(query,'\s+',' ','g') statement
            from pg_stat_statements join pg_database on dbid=oid
            where datname in ('hub','issuer') and userid in
                (select oid from pg_roles where rolname in ('hub','issuer'))
            order by total_exec_time desc limit 12
        ) profile
    """,
        )
    )


def audit(s, created):
    total = 5000 + len(created)
    local = sql(
        s,
        "hub",
        """
        select id,document_number,extract(epoch from issued_at),owner_id
        from tasks where status='ISSUED' and next_action is null and not discrepancy and not unreadable
    """,
    )
    external = sql(
        s,
        "issuer",
        """
        select o.id,d.number,extract(epoch from d.issued_at),count(e.id)
        from operations o left join documents d on d.operation_id=o.id
        left join execution_log e on e.operation_id=o.id group by o.id,d.number,d.issued_at
    """,
    )
    results = {}
    new = {}
    for line in local.splitlines():
        task, number, ts, owner = line.split("|")
        results[task] = (number, ts)
        if int(number) > 6000:
            new[task] = owner
    assert new == created
    assert len(results) == len({v[0] for v in results.values()}) == total
    assert len(external.splitlines()) == total
    for line in external.splitlines():
        task, number, ts, count = line.split("|")
        assert results[task] == (number, ts) and count == "1"
    for user in ("anna", "ivan", "operator"):
        s.login(user)
        expected = (
            total if user == "operator" else 2500 + list(created.values()).count(user)
        )
        assert s.request(ALL)["total"] == s.request(REPORT)["total"] == expected
        if user != "operator":
            other = next(k for k, v in created.items() if v != user)
            s.request("/api/tasks/" + other, status=404)
            s.request("/api/tasks/" + other + "/retry", {}, status=403)
            s.request(ACTIVE, status=403)
    assert s.request(ACTIVE)["counts"] == {"active": 0, "deferred": 0}
    print(
        "PASS matching numbers, timestamps, owners, report totals and one execution each:",
        total,
        flush=True,
    )
    return total


def recovery(s, created):
    s.configure(offline=True)
    s.login("anna")
    batch = parallel(20, lambda _: s.create())
    assert len(set(batch)) == 20 and not set(batch).intersection(created)
    batch_ids = ",".join(f"'{uuid.UUID(item)}'" for item in batch)
    created.update(dict.fromkeys(batch, "anna"))
    wait_for(
        "20 failed deliveries",
        lambda: sql(s, "hub", "select count(*) from tasks where failures>0") == "20",
    )
    s.compose("restart", "hub")
    s.ready()
    s.login("operator")
    wait_for("20 active problems", lambda: s.request(ACTIVE)["total"] == 20, 90)
    assert s.request(ALL)["total"] == len(created) + 5000
    assert s.request(REPORT)["total"] == 5000 + len(created) - len(batch)
    print("Offline backlog survived restart, restoring issuer", flush=True)
    schedule = sql(
        s,
        "hub",
        """
        select extract(epoch from now()), extract(epoch from next_at-now()) from tasks
        where next_action is not null order by next_at
    """,
    ).splitlines()
    assert len(schedule) == len(batch)
    ready_at = schedule[0].split("|")[0]
    retry_in = [float(row.split("|")[1]) for row in schedule]
    start = time.perf_counter()
    s.configure()
    samples = []

    def drained():
        left = 5000 + len(created) - s.request(REPORT)["total"]
        if not samples or samples[-1][1] != left:
            samples.append([round(time.perf_counter() - start, 3), left])
        return left == 0

    wait_for("automatic drain", drained, 180)
    print("Automatic drain (seconds, outstanding)", samples, flush=True)
    # Estimate recovery phases from server history, using the same PostgreSQL clock.
    phases = sql(
        s,
        "hub",
        f"""
        select extract(epoch from min(h.at) filter(where kind='CHECK'))-{ready_at},
               extract(epoch from min(h.at) filter(where kind='SEND'))-{ready_at},
               extract(epoch from t.issued_at)-{ready_at}
        from history h join tasks t on h.task_id=t.id
        where t.id in ({batch_ids}) and h.at>=to_timestamp({ready_at})
        group by t.id
    """,
    )
    triples = [list(map(float, line.split("|"))) for line in phases.splitlines()]
    assert len(triples) == len(batch)
    return {
        "observed_s_remaining": samples,
        "scheduled_in_s": distribution(retry_in),
        "check_s": distribution([t[0] for t in triples]),
        "send_s": distribution([t[1] for t in triples]),
        "issue_s": distribution([t[2] for t in triples]),
    }


def verify(s, stats, created):
    stats["sql"] = database_profile(s)
    stats["sql_totals"] = json.loads(
        sql(
            s,
            "hub",
            """
        select json_agg(t) from (
            select datname, round(sum(total_exec_time)::numeric,2) total_ms,
                sum(temp_blks_written) temp_blocks_written,
                sum(shared_blks_read) shared_blocks_read
            from pg_stat_statements join pg_database on dbid=oid
            where userid in (select oid from pg_roles where rolname in ('hub','issuer'))
            group by datname
        ) t
    """,
        )
    )
    s.login("operator")
    wait_for(
        "all measured issues", lambda: s.request(REPORT)["total"] == 5000 + len(created)
    )
    stats["checked_before_outage"] = audit(s, created)
    timing = sql(
        s,
        "hub",
        """
        select extract(epoch from issued_at-created_at)*1000,
               extract(epoch from h.at-created_at)*1000
        from tasks t join history h on t.id=h.task_id
        where document_number>6000 and h.kind in ('CALLBACK_APPLIED','CHECK_APPLIED')
    """,
    )
    pairs = [list(map(float, line.split("|"))) for line in timing.splitlines()]
    assert len(pairs) == len(created)
    stats["created_to_issue_ms"] = distribution([p[0] for p in pairs])
    stats["created_to_confirmation_ms"] = distribution([p[1] for p in pairs])
    stats["outage"] = recovery(s, created)
    stats["checked_after_outage"] = audit(s, created)
    stats["plans"] = compare_queries(s)
    stats["control_ms"] = control(s)


def control(s):
    # Same authenticated user and HTTP transport, with and without database work.
    s.login("anna")
    results = {}
    for label, route in (("me", "/api/me"), ("register", ALL), ("report", REPORT)):

        def once(_, route=route, label=label):
            start = time.perf_counter()
            response = s.request(route)
            elapsed = (time.perf_counter() - start) * 1000
            assert response.get("id") == "anna" if label == "me" else response["rows"]
            return elapsed

        serial = [once(i) for i in range(50)]
        bursts = [ms for _ in range(10) for ms in parallel(20, once)]
        results[label] = {
            "serial": distribution(serial),
            "burst20": distribution(bursts),
        }
    return results


def scans(node):
    if "Scan" in node["Node Type"]:
        yield [
            node["Node Type"],
            node.get("Index Name", node.get("Relation Name")),
            node["Actual Rows"],
        ]
    for child in node.get("Plans", []):
        yield from scans(child)


def compare_queries(s):
    # Read-only diagnostics after the timed phases. Compare identical result sets.
    page = """
        select id,title,status,created_at,document_number,issued_at,discrepancy,
            exists(select 1 from tasks child where child.correction_of=task_overview.id) corrected,
            rejection from task_overview where owner_id='anna'
    """
    dates = """ and status='ISSUED' and (issued_at at time zone 'UTC')::date
                between '2025-01-01' and '2099-12-31'"""
    register = page + " order by created_at desc,id limit 20"
    report = page + dates + " order by issued_at desc,id limit 20"
    count = "select count(*) from task_overview where owner_id='anna'" + dates

    def candidate(query):
        return query.replace(
            "where child.correction_of=",
            "where child.correction_of is not null and child.correction_of=",
        ).replace(
            dates,
            " and status='ISSUED' and issued_at>='2025-01-01 UTC' and issued_at<'2100-01-01 UTC'",
        )

    measures = {}
    for label, query in [("register", register), ("report", report), ("count", count)]:
        other = candidate(query)
        assert sql(s, "hub", query) == sql(s, "hub", other)
        # Keep each command short enough for Windows. Alternate the two plans in each session.
        runs = {"baseline": [], "candidate": []}
        for _ in range(3):
            explain = "explain (analyze,buffers,timing off,format json) "
            output = sql(s, "hub", (explain + query + ";" + explain + other + ";") * 7)
            for _ in range(7):
                for series in runs.values():
                    parsed, end = json.JSONDecoder().raw_decode(output)
                    series.append(parsed[0])
                    output = output[end:].lstrip()
            assert not output
        measures[label] = {}
        for variant, series in runs.items():
            measures[label][variant] = {
                "execution_ms": distribution([p["Execution Time"] for p in series]),
                "buffer_hits": series[-1]["Plan"]["Shared Hit Blocks"],
                "scans": list(scans(series[-1]["Plan"])),
            }
    return measures
