# SPDX-License-Identifier: Apache-2.0
"""Act 4 of the demo, played for real: `claire` starts `job_conso_temp` and we wait for its
final state. Exit code 0 only if the run ends `complete`.

Why this check exists (2026-09-28): the smoke run R1 runs a SMOKE job, not the
demo job. The day the demo job went through the vault (debt 28), it ended with
`AWS Error ACCESS_DENIED` while the preflight stayed GREEN — four defects stacked on the
`pull-secrets-and-files` path, which no check looked at.

Usage: uv run --project dev/seed python dev/seed/act4.py [--api URL] [--tenant ID] [--timeout-s S]
The created run is kept: it is the one the runs screen shows.
"""

from __future__ import annotations

import argparse
import sys
import time
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))

from graal_seed import config  # noqa: E402
from graal_seed.steps import STEPS, INFRA_NAME, Options, build, execute  # noqa: E402

TERMINAL_STATES = {"complete", "completed", "failed", "error", "killed", "cancelled"}


def main() -> int:
    p = argparse.ArgumentParser(
        description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter
    )
    p.add_argument("--api", default="http://localhost:8080")
    p.add_argument("--tenant", default="energie-demo")
    p.add_argument(
        "--timeout-s", type=int, default=300, help="maximum wait for the run, in seconds (default 300)"
    )
    args = p.parse_args()

    cfg = config.load(args.api, args.tenant, None)
    ctx = build(cfg, Options(), lambda _m: None)
    # --check fills ctx.ids (project, job…) without creating anything.
    execute(ctx, "verify", STEPS)
    job = ctx.api_user.find("/jobs", "job", name="job_conso_temp")
    infra = ctx.api_user.find("/infrastructures", "infrastructure", name=INFRA_NAME)
    if not job or not infra:
        print(
            f"✘ act 4: job ({bool(job)}) or infrastructure {INFRA_NAME} ({bool(infra)}) missing — run seed.py first"
        )
        return 1
    code, run = ctx.api_user.status(
        "POST",
        f"/jobs/{job['id']}/runs",
        "jobrun",
        {
            "name": "preflight act 4",
            "description": "preflight run",
            "infrastructure_id": infra["id"],
        },
    )
    if code not in (200, 201) or not isinstance(run, dict) or not run.get("id"):
        print(f"✘ act 4: POST /jobs/{{id}}/runs → {code} {str(run)[:200]}")
        return 1
    t0 = time.monotonic()
    state = "?"
    while time.monotonic() - t0 < args.timeout_s:
        lu = ctx.api_user.get(f"/jobs/{job['id']}/runs/{run['id']}", "jobrun") or {}
        state = str(lu.get("status") or lu.get("state") or "?").lower()
        if state in TERMINAL_STATES:
            break
        time.sleep(5)
    duration = time.monotonic() - t0
    # The run writes under curated/: we observe it (proof that the job produced), then PURGE — the
    # demo must start from an empty curated/ (DataStep), and this check runs at T-15.
    written = [o for o in ctx.storage.list_items(ctx.cfg.bucket, "curated/") if o.key_name.endswith(".parquet")]
    purges = ctx.storage.delete_prefix(ctx.cfg.bucket, "curated/")
    if state in ("complete", "completed") and written:
        print(
            f"✔ act 4: run {run['id']} '{state}' in {duration:.0f} s (claire, job_conso_temp, {INFRA_NAME}), "
            f"{len(written)} Parquet under curated/ — purged ({purges} object(s)), the demo starts again from empty"
        )
        return 0
    if state in ("complete", "completed"):
        print(f"✘ act 4: run {run['id']} '{state}' but NO Parquet under curated/ — the job wrote nothing")
        return 1
    print(
        f"✘ act 4: run {run['id']} '{state}' after {duration:.0f} s — "
        f"kubectl --context k3d-graal -n graal-run logs <pod> --all-containers"
    )
    return 1


if __name__ == "__main__":
    raise SystemExit(main())
