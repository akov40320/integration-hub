"""Generate per-installation local Compose credentials once."""
from pathlib import Path
import secrets

env = Path(__file__).resolve().parents[1] / ".env"
if not env.exists():
    with env.open("x", encoding="ascii") as output:
        for name in ("DB_ADMIN", "HUB_DB", "ISSUER_DB", "SERVICE_TOKEN"):
            print(f"{name}={secrets.token_hex(32)}", file=output)
    env.chmod(0o600)
    print("Created local .env")
else:
    print("Keeping existing .env")
