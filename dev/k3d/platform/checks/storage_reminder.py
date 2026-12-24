# SPDX-License-Identifier: Apache-2.0
"""D8 of two-replicas.sh: calls POST /tenants/<id>/storage (9e27385b) again with the platform token
of the seed and prints the returned bucket. Idempotence is judged alongside: fingerprint of the SEALED
secret in the database before/after (never the cleartext), same bucket, act 4 still green.

    uv run --project dev/seed python dev/k3d/platform/checks/storage_reminder.py --api http://127.0.0.1:P
"""

from __future__ import annotations

import argparse
import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[3] / "seed"))
from graal_seed import config  # noqa: E402
from graal_seed.steps import Options, build  # noqa: E402


def main() -> int:
    p = argparse.ArgumentParser()
    p.add_argument("--api", required=True)
    p.add_argument("--tenant", default="graal-admin")
    a = p.parse_args()
    ctx = build(config.load(a.api, a.tenant, None), Options(without_env=True), lambda _m: None)
    tenant_name = ctx.api_admin.post(f"/tenants/{a.tenant}/storage", "tenant", None)
    print((tenant_name.get("metadata") or {}).get("libraries-blob-storage-bucket") or "")
    return 0


if __name__ == "__main__":
    sys.exit(main())
