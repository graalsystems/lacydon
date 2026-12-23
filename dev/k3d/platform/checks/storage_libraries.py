# SPDX-License-Identifier: Apache-2.0
"""Does the tenant have library storage? READ probe (GET /libraries), so that
two-replicas.sh names the EXPECTED failure of act 4 instead of a silent red.

On k3d, graal-admin (Liquibase seed, metadata '{}') lacks the libraries-blob-storage-* keys:
the code of a job is never attached to it and every run fails. The fix — reprovisioning
the storage of an EXISTING tenant (createTenantResources is only called on POST /tenants) — is a
backend debt; a PATCH of the tenant would write the secrets in cleartext (ADR 0015).

Output: "no-storage" (400 TENANT_CONFIGURATION_ERROR), "storage" (2xx), "unknown" otherwise.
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
    r = ctx.api_user.query_text("GET", "/libraries", "blobmetadata")
    try:
        code = r.json().get("code") if r.status_code >= 400 else None
    except (ValueError, AttributeError):
        code = None
    if r.status_code == 400 and code == "TENANT_CONFIGURATION_ERROR":
        print("no-storage")
    elif r.status_code < 300:
        print("storage")
    else:
        print(f"unknown (HTTP {r.status_code} {code})")
    return 0


if __name__ == "__main__":
    sys.exit(main())
