"""Collect Codex rollout records locally. Never edit the original logs."""
import argparse
import json
import os
import re
import subprocess
import zipfile
from collections import Counter
from datetime import datetime, timezone
from pathlib import Path
from tempfile import TemporaryDirectory
from urllib.parse import urlsplit

ROOT = Path(__file__).resolve().parents[1]
HOME = Path(os.environ.get("CODEX_HOME", Path.home() / ".codex"))
DATA = ROOT / ".session-data"
STAGE = DATA / "review"
LOCAL_FILTER = DATA / "redact.txt"
CALLS = {"function_call", "custom_tool_call"}
FIELDS = {
    "session_meta": "id timestamp originator cli_version parent_thread_id forked_from_id agent_path",
    "turn_context": "turn_id root_turn_id model effort",
    "token_usage_record": "thread_id turn_id model usage turn_token_usage thread_token_usage",
    "task_started": "type turn_id root_turn_id started_at",
    "task_complete": "type turn_id root_turn_id started_at completed_at duration_ms",
    "turn_aborted": "type turn_id reason",
    "error": "type turn_id message",
    "token_count": "type info",
    "agent_message": "type content",
    "message": "type role content",
}
for name in CALLS:
    FIELDS[name] = "type name namespace call_id arguments input status"
    FIELDS[name + "_output"] = "type call_id output"


def git(*args):
    return subprocess.run(["git", *args], cwd=ROOT, text=True, capture_output=True,
                          encoding="utf-8", check=True).stdout.strip()


def clean(text):
    # Apply before JSON encoding, including escaped paths inside tool output.
    for path, replacement in [(str(ROOT), "<PROJECT>"), (str(Path.home()), "<HOME>")]:
        for sep in (r"\\" + r"\\", r"\\", "\\", "/"):
            text = re.sub(re.escape(path.replace("\\", sep)), replacement, text, flags=re.I)
    if LOCAL_FILTER.exists():
        for literal in LOCAL_FILTER.read_text(encoding="utf-8-sig").splitlines():
            if literal.strip():
                text = text.replace(literal, "[redacted]")
    patterns = [
        r"(?i)\b[\w.+-]+@[\w.-]+\.[a-z]{2,}\b",
        r"(?i)\b(?:user-|acct_|page_space_|page_|org-)[\w-]{12,}",
        r"(?i)https?://[^/\s]+:[^/\s]+@",
        r"(?i)\b(?:sk-|ghp_|github_pat_|glpat-|AKIA)[a-z0-9_-]{12,}",
        r"(?i)\b(?:authorization|cookie|set-cookie|bearer|password|passwd|secret|api[_-]?key|access[_-]?token|refresh[_-]?token|postgres_password)\b[\\\x22'\s:=]+[^\r\n]+",
        r"-----BEGIN [^-]*PRIVATE KEY-----[\s\S]*?-----END [^-]*PRIVATE KEY-----",
    ]
    for pattern in patterns:
        text = re.sub(pattern, "[redacted]", text)
    return text


def sanitize(value):
    if isinstance(value, str):
        return clean(value)
    if isinstance(value, list):
        return [sanitize(v) for v in value]
    if isinstance(value, dict):
        return {k: sanitize(v) for k, v in value.items()}
    return value


def dumps(value):
    return json.dumps(value, ensure_ascii=False, indent=2) + "\n"


def discover():
    # Only inspect headers until the project or a parent session matches.
    headers = {}
    for folder in ("sessions", "archived_sessions"):
        for path in (HOME / folder).rglob("rollout-*.jsonl"):
            with path.open("rb") as stream:
                line = stream.readline()
            if not line.strip():
                continue
            try:
                row = json.loads(line)
            except (ValueError, UnicodeError):
                continue
            if isinstance(row, dict) and row.get("type") == "session_meta":
                m = row["payload"]
                headers.setdefault(m["id"], (path, m))
    selected = {i for i, (_, m) in headers.items()
                if m.get("cwd") and Path(m["cwd"]).resolve() == ROOT}
    while True:
        children = {i for i, (_, m) in headers.items() if m.get("parent_thread_id") in selected}
        if children <= selected:
            break
        selected |= children
    if not selected:
        raise SystemExit("No project rollouts found. Check CODEX_HOME and project path.")
    return [headers[i] for i in sorted(selected)]


def collect(path, m):
    events, prompts, models = [], [], set()
    counts = Counter()
    usage, state, last, millis = None, "unknown", None, 0
    boundary = m.get("subagent_history_start_ordinal")
    excluded = Counter()
    with path.open("rb") as stream:
        for index, line in enumerate(stream):
            row = json.loads(line)
            ordinal = row.get("ordinal", index)
            if boundary is not None and 0 < ordinal < boundary:
                excluded["inherited"] += 1
                continue
            p = row["payload"]
            kind = row["type"]
            event = p.get("type") if kind in ("event_msg", "response_item") else kind
            if event not in FIELDS or (event == "message" and p.get("role") not in ("assistant", "user")):
                excluded["non_exported"] += 1
                continue
            body = {k: p[k] for k in FIELDS[event].split() if k in p}
            if event in ("message", "agent_message"):
                content = [c["text"] for c in p["content"] if c.get("type") in ("input_text", "output_text")]
                text = "\n".join(content)
                if text.startswith(("<skill>", "<environment_context>")):
                    excluded["injected_context"] += 1
                    continue
                body["content"] = content
                if p.get("role") == "user" or text.startswith("Message Type: NEW_TASK"):
                    prompts.append(ordinal)
            if event == "task_started":
                state = "in_progress"
            elif event in ("task_complete", "turn_aborted", "error"):
                state = event
                millis += p.get("duration_ms") or 0
            elif event in CALLS:
                counts[p.get("name", event)] += 1
            elif event == "token_count":
                usage = (p.get("info") or {}).get("total_token_usage") or usage
            if p.get("model"):
                models.add(p["model"])
            last = row["timestamp"]
            events.append(json.dumps(dict(timestamp=last, ordinal=ordinal, type=kind,
                                          payload=sanitize(body)), ensure_ascii=False))
    ident = m["id"]
    if not re.fullmatch(r"[a-zA-Z0-9_-]+", ident):
        raise ValueError("Unexpected session id")
    record = dict(id=ident, parent=m.get("parent_thread_id"), tool=m.get("originator"),
                  version=m.get("cli_version"), models=sorted(models), started_at=m["timestamp"],
                  last_event_at=last, ended_at=last if state in ("task_complete","turn_aborted") else None,
                  last_turn=state, task_event_ordinals=prompts, completed_turn_ms=millis or None,
                  tokens=usage, tool_calls=sum(counts.values()), calls_by_name=counts,
                  cost=None, currency=None, excluded=excluded, log=f"logs/{ident}.jsonl")
    return record, "\n".join(events) + "\n"


def snapshot():
    DATA.mkdir(exist_ok=True)
    notes = DATA / "notes.json"
    annotations = json.loads(notes.read_text(encoding="utf-8")) if notes.exists() else {}
    records = []
    with TemporaryDirectory(dir=DATA) as directory:
        temp = Path(directory)
        (temp / "logs").mkdir()
        for path, meta in discover():
            record, log = collect(path, meta)
            key = record["id"]
            record["annotation"] = annotations.setdefault(key, dict(stage=None, task=None, outcome=None))
            records.append(record)
            (temp / record["log"]).write_text(log, encoding="utf-8")
        notes.write_text(dumps(annotations), encoding="utf-8")
        now = datetime.now(timezone.utc)
        start = min(datetime.fromisoformat(r["started_at"]) for r in records)
        manifest = dict(snapshot_at=now.isoformat(), commit=git("rev-parse","HEAD"),
                        repository=None, elapsed_seconds=(now-start).total_seconds(),
                        sum_completed_turn_ms=sum(r["completed_turn_ms"] or 0 for r in records),
                        sessions=records)
        (temp / "registry.json").write_text(dumps(manifest), encoding="utf-8")
        for src, dst in [("interventions.md","interventions.md"), ("sessions.md","README.md")]:
            (temp / dst).write_bytes((ROOT / "docs" / src).read_bytes())
        if STAGE.exists():
            old = DATA / ("review-" + now.strftime("%Y%m%dT%H%M%S%fZ"))
            STAGE.rename(old)
        temp.rename(STAGE)
    for r in records:
        print(r["id"], r["last_turn"], r["tool_calls"], "calls", r["annotation"]["stage"])
    print("Local review only:", STAGE)


def pack(url):
    parsed = urlsplit(url)
    if parsed.scheme != "https" or not parsed.hostname or parsed.username or parsed.query or parsed.fragment:
        raise SystemExit("Supply a public-form HTTPS repository URL without credentials or parameters.")
    registry = json.loads((STAGE / "registry.json").read_text(encoding="utf-8"))
    if registry["commit"] != git("rev-parse","HEAD") or git("status","--porcelain"):
        raise SystemExit("Commit changes and refresh the snapshot first.")
    sessions = registry["sessions"]
    sources = discover()
    if {r["id"] for r in sessions} != {m["id"] for _, m in sources}:
        raise SystemExit("Session list changed. Refresh the snapshot.")
    cutoff = datetime.fromisoformat(registry["snapshot_at"]).timestamp()
    if any(path.stat().st_mtime > cutoff for path, _ in sources):
        raise SystemExit("A log was updated. Refresh and review the snapshot.")
    files = ["README.md", "interventions.md"]
    for r in sessions:
        if not all(r["annotation"].get(k) for k in ("task","stage","outcome")) or not r["ended_at"]:
            raise SystemExit("Finish sessions and fill annotations before packing: " + r["id"])
        files.append(r["log"])
    registry["repository"] = url
    archive = DATA / "agent-sessions.zip"
    with zipfile.ZipFile(archive, "x", zipfile.ZIP_DEFLATED) as out:
        out.writestr("registry.json", dumps(registry))
        for filename in files:
            path = (STAGE / filename).resolve()
            if not path.is_relative_to(STAGE.resolve()):
                raise ValueError("Invalid archive path")
            out.write(path, filename)
    with zipfile.ZipFile(archive) as check:
        if check.testzip() is not None:
            raise ValueError("Corrupt archive")
    print(archive)


if __name__ == "__main__":
    cli = argparse.ArgumentParser(description=__doc__)
    cli.add_argument("--pack-reviewed", metavar="REPOSITORY_HTTPS_URL")
    args = cli.parse_args()
    if args.pack_reviewed:
        pack(args.pack_reviewed)
    else:
        snapshot()
