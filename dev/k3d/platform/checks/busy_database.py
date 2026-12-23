# SPDX-License-Identifier: Apache-2.0
"""D7 of two-replicas.sh: while a session holds `s_system.project` in ACCESS EXCLUSIVE,
GET /projects must return 503 DATABASE_BUSY with Retry-After (lock_timeout 5 s, 2eb44025), and not
a 500 nor an endless wait.

    uv run --project dev/seed python dev/k3d/platform/checks/busy_database.py --api http://127.0.0.1:P
"""

from __future__ import annotations

import argparse
import sys
import time
from pathlib import Path

import httpx

sys.path.insert(0, str(Path(__file__).resolve().parents[3] / "seed"))
from graal_seed import config  # noqa: E402
from graal_seed.steps import Options, build  # noqa: E402


def main() -> int:
    p = argparse.ArgumentParser()
    p.add_argument("--api", required=True)
    a = p.parse_args()
    ctx = build(config.load(a.api, "graal-admin", None), Options(without_env=True), lambda _m: None)
    started = time.time()
    r = httpx.get(f"{a.api}/api/v1/projects", timeout=30, headers={
        "Authorization": f"Bearer {ctx.api_user._access_token()}", "X-Tenant": "graal-admin",
        "Accept": "application/vnd.graal.systems.v1.project+json"})
    duration = time.time() - started
    try:
        code = r.json().get("code")
    except ValueError:
        code = None
    retry_after = r.headers.get("Retry-After")
    print(f"HTTP {r.status_code} {code} Retry-After={retry_after} in {duration:.1f} s")
    return 0 if r.status_code == 503 and code == "DATABASE_BUSY" and retry_after else 1


if __name__ == "__main__":
    sys.exit(main())
