# SPDX-License-Identifier: Apache-2.0
"""D5 of two-replicas.sh: a workspace ticket is exchanged only ONCE, whichever
graal-api replica receives it (ADR 0028).

Trial mode (graal-admin tenant, platform-admin plays claire: the seed reads dev/.env itself).
Each replica is reached through its own port-forward; the workspace host (`<id>.ws.<domain>`) is
set in the Host header, as the ingress would, with `X-Forwarded-Proto: https`.

    uv run --project dev/seed python dev/k3d/platform/checks/workspace_two_replicas.py \
        --replica-a http://127.0.0.1:P1 --replica-b http://127.0.0.1:P2 [--domain graal.localhost]

Exit code: 0 if every check is green.
"""

from __future__ import annotations

import argparse
import sys
import time
import uuid
from pathlib import Path

import httpx

sys.path.insert(0, str(Path(__file__).resolve().parents[3] / "seed"))
from graal_seed import config  # noqa: E402
from graal_seed.steps import STEPS, INFRA_NAME, Options, build, execute  # noqa: E402

TENANT = "graal-admin"
results: list[bool] = []


def verdict(item_name: str, ok: bool, detail: str = "") -> bool:
    results.append(ok)
    print(f"  {'✓' if ok else '✘'} {item_name}{' — ' + detail if detail else ''}", flush=True)
    return ok


def main() -> int:
    p = argparse.ArgumentParser()
    p.add_argument("--replica-a", required=True)
    p.add_argument("--replica-b", required=True)
    p.add_argument("--domain", default="graal.localhost")
    p.add_argument("--type", default="jupyter")
    p.add_argument("--wait-s", type=int, default=900, help="maximum wait for 'running', in s")
    p.add_argument("--creations", type=int, default=16,
                   help="workspaces created in a row: the Service name (ws-<sig40>) must pass whatever the id")
    a = p.parse_args()

    cfg = config.load(a.replica_a, TENANT, None)
    ctx = build(cfg, Options(without_env=True), lambda _m: None)
    execute(ctx, "verify", STEPS)
    api = ctx.api_user
    infra = api.find("/infrastructures", "infrastructure", name=INFRA_NAME)
    if not infra:
        verdict("seed infrastructure present", False, INFRA_NAME)
        return 1

    # Successive creations (825fefe7): before, the `<sig40>-workspace` Service was refused by
    # Kubernetes (DNS-1035) as soon as the SHA-1 of the id started with a digit, ~10 times out of 16.
    # The tenant's quota is 5 workspaces (400 QUOTA_EXCEEDED beyond): each workspace created
    # after the first is deleted right away.
    created_items: list[str] = []
    codes: list[int] = []
    for _ in range(a.creations):
        r = api.query_text("POST", "/workspaces", "workspace", body={
            "name": f"two-replicas-{uuid.uuid4().hex[:6]}",
            "description": "two-replica k3d check, deleted at the end",
            "type": a.type, "version": "1",
            "instance_type": "Standard_Development_D2_v1", "infrastructure_id": infra["id"]})
        codes.append(r.status_code)
        if r.status_code in (200, 201):
            created_items.append(r.json()["id"])
            if len(created_items) > 1:
                api.delete(f"/workspaces/{created_items[-1]}")
    verdict(f"{a.creations} workspace creations", len(created_items) == a.creations,
            f"codes {sorted(set(codes))}, {len(created_items)} created")
    if not created_items:
        return 1
    wid = created_items[0]
    try:
        started, status = time.time(), None
        while time.time() - started < a.wait_s:
            status = api.get(f"/workspaces/{wid}", "workspace").get("status")
            if status == "running":
                break
            time.sleep(10)
        if not verdict("space running", status == "running", f"{int(time.time() - started)} s, status {status}"):
            return 1

        token = api._access_token()
        s = httpx.post(f"{a.replica_a}/api/w/{wid}/_session",
                       headers={"Authorization": f"Bearer {token}", "X-Tenant": TENANT, "Accept": "application/json"})
        if not verdict("session (POST _session, replica A)", s.status_code == 201, f"HTTP {s.status_code}"):
            return 1
        url = s.json()["url"]
        host_name = f"{wid}.ws.{a.domain}"
        file_or_url_path = url.split(host_name, 1)[1]
        headers = {"Host": host_name, "X-Forwarded-Proto": "https", "X-Forwarded-Host": host_name}

        exchange = httpx.get(a.replica_a + file_or_url_path, headers=headers, follow_redirects=False)
        verdict("ticket exchanged on replica A", exchange.status_code == 303
                and any(c.startswith("__Host-graal_ws=") for c in exchange.headers.get_list("set-cookie")),
                f"HTTP {exchange.status_code}")
        replayed_b = httpx.get(a.replica_b + file_or_url_path, headers=headers, follow_redirects=False)
        verdict("same ticket REPLAYED on replica B: refused", replayed_b.status_code == 401,
                f"HTTP {replayed_b.status_code}")
        replayed_a = httpx.get(a.replica_a + file_or_url_path, headers=headers, follow_redirects=False)
        verdict("same ticket replayed on replica A: refused", replayed_a.status_code == 401,
                f"HTTP {replayed_a.status_code}")
    finally:
        for other in created_items:
            try:
                api.delete(f"/workspaces/{other}")
            except Exception:  # noqa: BLE001, S110 — already deleted above, or absent
                pass
        print(f"  {len(created_items)} workspace(s) deleted", flush=True)
    return 0 if all(results) else 1


if __name__ == "__main__":
    sys.exit(main())
