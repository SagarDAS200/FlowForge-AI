"""Create an isolated demo's credentials; never overwrite an existing file."""
import argparse
import os
import secrets
from pathlib import Path

parser = argparse.ArgumentParser(description=__doc__)
parser.add_argument("--output", default=".env.cloud")
parser.add_argument("--daily-limit", type=int, default=40)
parser.add_argument("--total-limit", type=int, default=500)
args = parser.parse_args()
if not 4 <= args.daily_limit <= 100 or not args.daily_limit <= args.total_limit <= 1000:
    parser.error("daily limit must be 4-100, total limit must be daily limit-1000")
path = Path(args.output)
with os.fdopen(os.open(path, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600), "w") as file:
    file.write(
        "# Private local file; never commit or share. Default is loopback only.\n"
        f"FLOWFORGE_POSTGRES_ADMIN_PASSWORD={secrets.token_hex(32)}\n"
        f"FLOWFORGE_DB_PASSWORD={secrets.token_hex(32)}\n"
        f"FLOWFORGE_RABBIT_PASSWORD={secrets.token_hex(32)}\n"
        "FLOWFORGE_PUBLIC_HOST=http://localhost\n"
        "FLOWFORGE_HTTP_PORT=18080\n"
        "FLOWFORGE_HTTPS_PORT=18443\n"
        f"FLOWFORGE_DEMO_DAILY_LIMIT={args.daily_limit}\n"
        f"FLOWFORGE_DEMO_TOTAL_LIMIT={args.total_limit}\n"
    )
print(f"Created {path.name} with private random credentials (values not printed).")
