"""Local-only controls for the demo issuer. Never display service credentials."""
import argparse
import json
import os
import uuid
from pathlib import Path
from urllib.request import Request, urlopen

BASE = "http://127.0.0.1:18081"


def control(path, data, method):
    token = os.environ.get("SERVICE_TOKEN")
    if not token:
        env = Path(__file__).resolve().parents[1] / ".env"
        token = next(line.split("=", 1)[1] for line in env.read_text().splitlines()
                     if line.startswith("SERVICE_TOKEN="))
    req = Request(BASE + path, json.dumps(data).encode(), method=method, headers={
        "Authorization": "Bearer " + token, "Content-Type": "application/json"})
    with urlopen(req, timeout=10) as res:
        return res.read().decode()


def configure(*, offline=False, lose=False, delay=0, broken=False):
    return control("/demo/simulation", {
        "offline": offline, "loseNextReply": lose, "delaySeconds": delay, "brokenNotification": broken
    }, "PUT")


def replay(operation, stale=False, broken=False):
    op = uuid.UUID(str(operation))
    control(f"/demo/replay/{op}?stale={str(stale).lower()}&broken={str(broken).lower()}", {}, "POST")


if __name__ == "__main__":
    cli = argparse.ArgumentParser(description=__doc__)
    commands = cli.add_subparsers(dest="action",required=True)
    commands.add_parser("reset")
    commands.add_parser("offline")
    fault = commands.add_parser("configure")
    fault.add_argument("--lose-next-reply",action="store_true")
    fault.add_argument("--broken", action="store_true")
    fault.add_argument("--delay",type=int,default=0,help="Seconds to hold new notifications (0..3600)")
    resend = commands.add_parser("replay")
    resend.add_argument("id",type=uuid.UUID)
    resend.add_argument("--stale",action="store_true")
    resend.add_argument("--broken",action="store_true")
    args = cli.parse_args()
    if args.action=="replay":
        replay(args.id,args.stale,args.broken)
        print("Acknowledged",args.id)
    elif args.action=="configure":
        if not 0 <= args.delay <= 3600:
            cli.error("Delay must be between 0 and 3600 seconds")
        print(configure(lose=args.lose_next_reply,delay=args.delay,broken=args.broken))
    else:
        print(configure(offline=args.action=="offline"))
