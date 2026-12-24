#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""graal demo seed — idempotent, replayable, against the API.

Usage:
  dev/seed/seed.py [--api URL] [--tenant ID] [options]     puts the platform in the demo's starting state
  dev/seed/seed.py --check [...]                            creates nothing; exit code = state
  dev/seed/seed.py --reset [...]                            deletes what the seed created (and nothing else)

Exit codes: 0 everything is in place · 1 at least one object is missing or failed ·
            2 (seed) a step is blocked by a workstream · 3 (--check) the demo tenant is absent.

Variables: GRAAL_DEMO_PASSWORD (password of claire and admin-demo, never written); dev/.env for the rest.
"""

from __future__ import annotations

import argparse
import os
import subprocess
import sys
from shutil import which as shutil_which
import time
from pathlib import Path

_HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(_HERE))

# ┌─ RELAUNCHING ITSELF UNDER `uv`, FROM ITS OWN FOLDER ─────────────────────────────────────────┐
# │ The dependencies (httpx, boto3, pyarrow, numpy) live in the `pyproject.toml` next door.      │
# │ The shebang carried `uv run --project <absolute path of a worktree>`: the script only ran    │
# │ from THAT worktree, and returned `ModuleNotFoundError: numpy` everywhere else — measured     │
# │ from the main clone on 2026-09-26. An absolute path in a shebang is a path that              │
# │ will be wrong for everyone except its author.                                                │
# │                                                                                              │
# │ So we relaunch ourselves, with the project deduced from `__file__`. `GRAAL_SEED_UNDER_UV`     │
# │ cuts the recursion; passing `--project` explicitly disables it too (we are already inside).  │
# └──────────────────────────────────────────────────────────────────────────────────────────────┘
if not os.environ.get("GRAAL_SEED_UNDER_UV"):
    try:
        import httpx  # noqa: F401
    except ModuleNotFoundError:
        if not shutil_which("uv"):
            sys.exit("missing dependencies and `uv` not found: `pipx install uv`, or `uv run --project "
                     f"{_HERE} {Path(__file__).name} …`")
        os.environ["GRAAL_SEED_UNDER_UV"] = "1"
        sys.exit(subprocess.call(["uv", "run", "--project", str(_HERE), str(Path(__file__).resolve()), *sys.argv[1:]]))

from graal_seed import config  # noqa: E402
from graal_seed.steps import STEPS, Context, Options, build, execute  # noqa: E402


def _journal(message: str) -> None:
    print(message, file=sys.stderr, flush=True)


def main(argv: list[str] | None = None) -> int:
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    p.add_argument("--api", default="http://localhost:8080", help="graal-api URL (default: http://localhost:8080)")
    p.add_argument("--tenant", default="energie-demo", help="demo tenant (graal-admin = trial mode)")
    p.add_argument("--data-dir", type=Path, default=None, help=f"fetch.py data (default: {config.DATA_DIR})")
    mode = p.add_mutually_exclusive_group()
    mode.add_argument("--check", action="store_true", help="check without creating anything")
    mode.add_argument("--reset", action="store_true", help="delete what the seed created")
    p.add_argument("--without-data", action="store_true", help="do not touch S3")
    p.add_argument("--keep-data", action="store_true", help="--reset: keep the S3 data")
    p.add_argument("--without-csv", action="store_true", help="do not upload the raw 2025 CSV (38 MiB)")
    p.add_argument(
        "--open-grant", action="store_true", help="DEV: open the password grant on the realm's graal-ui if closed"
    )
    p.add_argument(
        "--without-env",
        action="store_true",
        help="read and write nothing for the MCP agent in dev/.env (seed of an environment other than stack A: k3d…)",
    )
    p.add_argument(
        "--force-env",
        action="store_true",
        help="write to dev/.env even if --api is not stack A (GRAAL_PILE_A_API, default http://localhost:8080)",
    )
    p.add_argument("--measure-run", action="store_true", help="measure POST /jobs/{id}/runs (the created run is deleted)")
    p.add_argument(
        "--reset-force",
        action="store_true",
        help="--reset: delete even the objects without the seed mark (trial tenant only)",
    )
    p.add_argument(
        "--reset-tenant",
        action="store_true",
        help="--reset: also delete the tenant and its realm (only if it carries the seed mark)",
    )
    p.add_argument("--kubeconfig", type=Path, default=None, help="create the ce-cluster infrastructure with this kubeconfig")
    p.add_argument("--k8s-context", default="", help="kubeconfig context (default: the current one)")
    p.add_argument(
        "--in-cluster",
        action="store_true",
        help="create the ce-cluster infrastructure in in-cluster mode (graal-api INSIDE the cluster: dev, prod)",
    )
    p.add_argument("--steps", default="", help="subset of steps (name prefixes, comma-separated)")
    args = p.parse_args(argv)

    try:
        cfg = config.load(args.api, args.tenant, args.data_dir)
    except config.ConfigError as e:
        _journal(f"FAILED: {e}")
        return 1
    options = Options(
        without_data=args.without_data,
        keep_data=args.keep_data,
        without_csv=args.without_csv,
        open_grant=args.open_grant,
        without_env=args.without_env,
        force_env=args.force_env,
        measure_run=args.measure_run,
        reset_tenant=args.reset_tenant,
        reset_force=args.reset_force,
        kubeconfig=args.kubeconfig,
        k8s_context=args.k8s_context,
        in_cluster=args.in_cluster,
    )
    action = "verify" if args.check else "delete" if args.reset else "apply"
    _journal(
        f"seed graal — {action} · API {cfg.api_url} · tenant {cfg.tenant}"
        f"{' (trial mode)' if cfg.trial_mode else ''} · S3 {cfg.s3_endpoint} · Keycloak {cfg.kc_url}"
    )
    steps = STEPS
    if args.steps:
        prefixes = [x.strip() for x in args.steps.split(",") if x.strip()]
        steps = [e for e in STEPS if any(e.item_name.startswith(pre) for pre in prefixes)]
    ctx: Context = build(cfg, options, _journal)
    t0 = time.monotonic()
    results = execute(ctx, action, steps)
    accounts = {
        s: sum(1 for _, e, _ in results if e.status == s) for s in ("ok", "absent", "blocked", "failed", "skipped")
    }
    _journal(
        f"── {accounts['ok']} ok · {accounts['absent']} missing · {accounts['blocked']} blocked · "
        f"{accounts['failed']} failed · {accounts['skipped']} skipped · {time.monotonic() - t0:.1f} s"
    )
    if action == "verify":
        tenant_name = next((e for et, e, _ in results if et.item_name == "tenant"), None)
        if tenant_name and tenant_name.status != "ok":
            return 3
        # A ○ (blocked by a workstream) is not a red: it is a pending decision, like A5 of the smoke test.
        return 0 if accounts["absent"] + accounts["failed"] == 0 else 1
    if action == "delete":
        return 0 if accounts["failed"] == 0 else 1
    if accounts["failed"] + accounts["absent"]:
        return 1
    return 2 if accounts["blocked"] else 0


if __name__ == "__main__":
    raise SystemExit(main())
