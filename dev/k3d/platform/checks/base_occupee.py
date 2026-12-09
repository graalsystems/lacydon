# SPDX-License-Identifier: Apache-2.0
"""D7 de deux-repliques.sh : pendant qu'une session tient `s_system.project` en ACCESS EXCLUSIVE,
GET /projects doit rendre 503 DATABASE_BUSY avec Retry-After (lock_timeout 5 s, 2eb44025), et non
un 500 ni une attente sans fin.

    uv run --project dev/seed python dev/k3d/platform/checks/base_occupee.py --api http://127.0.0.1:P
"""

from __future__ import annotations

import argparse
import sys
import time
from pathlib import Path

import httpx

sys.path.insert(0, str(Path(__file__).resolve().parents[3] / "seed"))
from graal_seed import config  # noqa: E402
from graal_seed.etapes import Options, construire  # noqa: E402


def main() -> int:
    p = argparse.ArgumentParser()
    p.add_argument("--api", required=True)
    a = p.parse_args()
    ctx = construire(config.charger(a.api, "graal-admin", None), Options(sans_env=True), lambda _m: None)
    debut = time.time()
    r = httpx.get(f"{a.api}/api/v1/projects", timeout=30, headers={
        "Authorization": f"Bearer {ctx.api_user._jeton()}", "X-Tenant": "graal-admin",
        "Accept": "application/vnd.graal.systems.v1.project+json"})
    duree = time.time() - debut
    try:
        code = r.json().get("code")
    except ValueError:
        code = None
    retry_after = r.headers.get("Retry-After")
    print(f"HTTP {r.status_code} {code} Retry-After={retry_after} en {duree:.1f} s")
    return 0 if r.status_code == 503 and code == "DATABASE_BUSY" and retry_after else 1


if __name__ == "__main__":
    sys.exit(main())
