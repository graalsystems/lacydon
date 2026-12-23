# SPDX-License-Identifier: Apache-2.0
"""Proof 2 of ADR 0087 — the POC WITH graal-api, redone for Polaris — on the stack brought up by poc-k3d.sh.

    dev/lock.sh stack-a 60m -- uv run --project dev/seed python dev/k3d/polaris/poc-k3d.py \
        [--api http://localhost:8195] [--wait-s 960] [--without-run] [--keep-job]

Who speaks for the `energie-demo` tenant: `claire` (USER token, the tenant's realm) if
GRAAL_DEMO_PASSWORD is in the shell environment — it is never read elsewhere, nor printed. Otherwise a
DISPOSABLE user of the tenant, `poc-polaris-<hex>` (created by the seed client, password generated in
memory, Tenant Privileged like claire), DELETED at the end with its assignments. Why not the MCP agent
of the seed: a warehouse requires an OWNER, and an application is not one (400 MISSING_OWNER,
measured on 2026-10-23) — and the energie-demo tenant of this database has no warehouse (`entrepot-energie`
missing). The `warehouse-polaris-poc` warehouse, the job and its assignments are deleted at the end.

Control of another tenant: `t_ml_demo` (tenant `ml-demo`, database of another graal-api of stack A), whose
tables are in the shared k3d JDBC; set up in Polaris under root so that Trino CAN read it.

Criteria (each COMPLIANT / MISMATCH + the measurement; exit code 0 only if everything is compliant):
  1. register: tables of the stack A JDBC registered in Polaris without copy (objects before = after),
     replay → unchanged, line "Polaris: registration from the JDBC catalog" in the log;
  2. rest: SELECT through graal-api → Trino rest → Polaris → vended credentials, same result as in jdbc;
     table record and history of the graal catalog read in Polaris; refusal of a table of another
     tenant (EXPLAIN check, still active);
  3. Keycloak token of the tenant's realm presented directly to Polaris → 401;
  4. PyIceberg run in graal-run (jobs/job_polaris.py), run token as `credential`, graal-api `catalog`
     block as is; red criterion (location under t_graal_admin/, register and read of an object of t_ml_demo) refused;
  5. principals and roles projected in Polaris (management API under a `root` token signed by the key of
     the POC issuer);
  6. reverse: the table written by the run enters the JDBC (`registered`), then the row is removed;
  7. footprint (docker stats).
Report: dev/data/polaris-k3d/criteria-<date>.txt (gitignored).
"""

from __future__ import annotations

import argparse
import base64
import hashlib
import json
import os
import re
import secrets
import subprocess
import sys
import time
from datetime import datetime
from pathlib import Path

HERE = Path(__file__).resolve().parent
ROOT_DIR = HERE.parents[2]
sys.path.insert(0, str(ROOT_DIR / "dev" / "seed"))

import httpx  # noqa: E402

from graal_seed import config  # noqa: E402
from graal_seed.api import Api  # noqa: E402
from graal_seed.config import env_get  # noqa: E402
from graal_seed.steps import (  # noqa: E402
    INFRA_NAME,
    JOB_NAME,
    ROLE_IDENTITY_USER,
    ROLE_TENANT_PRIVILEGED,
    Options,
    _permission_covered,
    _post_measurement_file,
    build,
    permissions,
    delete_assignment,
)
from graal_seed.keycloak import Provider, user_token  # noqa: E402

DATA = ROOT_DIR / "dev" / "data" / "polaris-k3d"
TENANT = "energie-demo"
NS = "t_energie_demo"
TABLE = "temperature_quotidienne"
TABLE_RUN = "preuve_polaris_run"
# ANOTHER tenant, present in the shared JDBC of k3d (database of another graal-api of stack A) and on the RGW.
OTHER_NS = "t_ml_demo"
CATALOG_CONTRIBUTOR = "0000-0000-0000-0048"
# Job Contributor (/run/*): the POC job may come from an interrupted pass, created by ANOTHER disposable user
# (deleted since) — the new one does not own it (measured on 2026-10-23: 403 "/run/create on job").
JOB_CONTRIBUTOR = "0000-0000-0000-0009"
TERMINAL_STATES = {"complete", "completed", "failed", "error", "killed", "cancelled"}
results: list[tuple[str, bool, str]] = []
lines: list[str] = []


def dire(text_value: str) -> None:
    print(text_value, flush=True)
    lines.append(text_value)


def criterion(item_name: str, ok: bool, detail: str = "") -> bool:
    results.append((item_name, ok, detail))
    dire(("COMPLIANT " if ok else "MISMATCH  ") + item_name + (f" — {detail}" if detail else ""))
    return ok


def sh(*cmd: str) -> str:
    return subprocess.run(cmd, check=False, capture_output=True, text=True).stdout.strip()


def jdbc_k3d(query_text: str) -> str:
    """The stack A JDBC catalog (`iceberg` database of the k3d Zalando cluster), through psql in its pod."""
    return sh("kubectl", "--context", "k3d-graal", "-n", "graal", "exec", "graal-postgres-cluster-0", "--",
              "psql", "-U", "postgres", "-d", "iceberg", "-Atc", query_text)


# ── graal-api ─────────────────────────────────────────────────────────────────────────────────────
REPORT = re.compile(r"Polaris: reconciliation( inverse)? — Report\[namespaces=(\d+), grantsRemoved=(\d+), registered=(\d+), "
                     r"updated=(\d+), unchanged=(\d+), failures=\[(.*)\]\]")
FAILED = re.compile(r"(?:^|, )(t_[a-z0-9_]+(?:\.[A-Za-z0-9_]+)?) : ")


def api(mode: str) -> float:
    """graal-api in another state of the switchover (flags, poc-k3d.sh api); returns the instant of the restart."""
    t = time.time()
    # Outside uv's virtual environment: api-image.sh runs the system python3 (PyYAML).
    env = {k: v for k, v in os.environ.items() if k not in ("VIRTUAL_ENV", "PYTHONHOME", "PYTHONPATH")}
    venv = os.environ.get("VIRTUAL_ENV")
    if venv:
        env["PATH"] = os.pathsep.join(p for p in env.get("PATH", "").split(os.pathsep) if not p.startswith(venv))
    r = subprocess.run([str(HERE / "poc-k3d.sh"), "api", mode], check=False, capture_output=True, text=True, env=env)
    if r.returncode != 0:
        raise SystemExit(f"poc-k3d.sh api {mode} : {r.stdout[-600:]} {r.stderr[-600:]}")
    dire(f"== graal-api in '{mode}' mode (switchover flags)")
    return t


def journal(container_spec: str, since: float) -> str:
    r = subprocess.run(["docker", "logs", "--since", str(int(since)), container_spec], check=False, capture_output=True, text=True)
    return r.stdout + r.stderr


def report(container_spec: str, since: float, inverse: bool, after: int = 0, timeout_s: int = 300) -> dict:
    """The report of the periodic pass (graal-api log), the n-th AFTER `since` (0 = the first)."""
    end_at = time.time() + timeout_s
    while time.time() < end_at:
        seen_keys = [m for m in REPORT.finditer(journal(container_spec, since)) if bool(m.group(1)) == inverse]
        if len(seen_keys) > after:
            m = seen_keys[after]
            text_value = m.group(7)
            chunks = FAILED.split(text_value)[1:]   # [name, message, name, message…]
            failures = [f"{chunks[k]} : {chunks[k + 1].rstrip(', ')}" for k in range(0, len(chunks) - 1, 2)]
            if not failures and text_value.strip():
                failures = [text_value]
            return {"namespaces": int(m.group(2)), "grantsRemoved": int(m.group(3)), "registered": int(m.group(4)),
                    "updated": int(m.group(5)), "unchanged": int(m.group(6)), "failures": failures}
        time.sleep(5)
    raise SystemExit(f"no{' reverse' if inverse else ''} reconciliation report in the log of {container_spec} within {timeout_s} s")


def sql(who_id: Api, warehouse: str, query_text: str) -> tuple[int, object]:
    return who_id.status("POST", f"/datawarehouses/{warehouse}/queries", "query", {"sql": query_text, "limit": 50})


def lines_of(r: object) -> list:
    return (r.get("rows") or []) if isinstance(r, dict) else []


def rgw_objects() -> int:
    import boto3
    from botocore.config import Config
    keys = dict(line.split("=", 1) for line in (ROOT_DIR / "dev/data/rgw-poc/keys.env").read_text().split() if "=" in line)
    s3 = boto3.client("s3", endpoint_url="http://127.0.0.1:7480", region_name="us-east-1",
                      aws_access_key_id=keys["POC_S3_ACCESS_KEY"], aws_secret_access_key=keys["POC_S3_SECRET_KEY"],
                      config=Config(s3={"addressing_style": "path"}))
    n = 0
    for page in s3.get_paginator("list_objects_v2").paginate(Bucket="graal-iceberg"):
        n += len(page.get("Contents", []))
    return n


# ── Polaris, directly (port published on 127.0.0.1) ───────────────────────────────────────────────────
def polaris_url() -> str:
    return f"http://127.0.0.1:{os.environ.get('GRAAL_PL_PORT', '18281')}"


def b64url(b: bytes) -> str:
    return base64.urlsafe_b64encode(b).rstrip(b"=").decode()


def der_to_raw(der: bytes) -> bytes:
    """Signature ECDSA DER (openssl) → r||s of 64 bytes (JWS ES256)."""
    assert der[0] == 0x30
    i = 2 if der[1] < 0x80 else 2 + (der[1] & 0x7F)
    out = b""
    for _ in range(2):
        assert der[i] == 0x02
        n = der[i + 1]
        v = der[i + 2:i + 2 + n].lstrip(b"\x00")
        out += v.rjust(32, b"\x00")
        i += 2 + n
    return out


def root_token(api_url: str) -> str:
    """A `root` JWT signed by the key of the POC issuer (dev/data/polaris-k3d/signing.pem, openssl), with the
    `kid` published by graal-api: the EXACT shape of those graal-api signs to administer Polaris."""
    disco = httpx.get(f"{api_url}/iceberg/oidc/.well-known/openid-configuration", timeout=10).json()
    kid = httpx.get(f"{api_url}/iceberg/oidc/jwks", timeout=10).json()["keys"][0]["kid"]
    now = int(time.time())
    header_row = b64url(json.dumps({"alg": "ES256", "kid": kid, "typ": "JWT"}).encode())
    body = b64url(json.dumps({"iss": disco["issuer"], "sub": "root", "aud": "polaris", "iat": now, "nbf": now - 30,
                               "exp": now + 300, "jti": os.urandom(8).hex(), "scope": "polaris", "azp": "graal-api",
                               "roles": ["PRINCIPAL_ROLE:ALL"]}).encode())
    signed = subprocess.run(["openssl", "dgst", "-sha256", "-sign", str(DATA / "signing.pem")],
                           input=f"{header_row}.{body}".encode(), capture_output=True, check=True).stdout
    return f"{header_row}.{body}.{b64url(der_to_raw(signed))}"


def polaris(http_method: str, file_or_url_path: str, token: str, body: dict | None = None) -> tuple[int, object]:
    r = httpx.request(http_method, polaris_url() + file_or_url_path, headers={"Authorization": f"Bearer {token}", "Polaris-Realm": "POLARIS"},
                      json=body, timeout=20)
    try:
        return r.status_code, r.json()
    except ValueError:
        return r.status_code, r.text[:200]


# ── The graal catalog (table record) ──────────────────────────────────────────────────────────────────
def record(who_id: Api, cleanup: dict) -> dict:
    """The TABLE table as the graal catalog serves it: on-demand synchronization of the `iceberg` layer
    (the technical catalog: JDBC in jdbc mode, Polaris in rest mode), then record and history. The layer, if
    this pass creates it, is deleted at the end."""
    before, _ = who_id.status("GET", "/layers/iceberg", "layer")
    c0, s = who_id.status("POST", "/layers/iceberg/synchronization", "catalogsync")
    if before == 404 and c0 in (200, 201, 202):
        lu, layer = who_id.status("GET", "/layers/iceberg", "layer")
        if lu == 200 and isinstance(layer, dict):
            cleanup["layer"] = layer.get("id")
    base = f"/layers/iceberg/databases/{NS}/tables/{TABLE}"
    c1, t = who_id.status("GET", base, "table")
    c2, snaps = who_id.status("GET", base + "/snapshots", "tablesnapshot")
    ids = sorted(str(x.get("snapshot_id")) for x in (snaps if isinstance(snaps, list) else []))
    fields = len((t or {}).get("columns") or (t or {}).get("fields") or []) if isinstance(t, dict) else 0
    return {"synchronisation": c0, "state": (s or {}).get("status") if isinstance(s, dict) else str(s)[:160],
            "record": c1 if c1 == 200 else f"{c1} {str(t)[:200]}", "columns": fields,
            "history": c2 if c2 == 200 else f"{c2} {str(snaps)[:300]}", "instantanes": len(ids), "ids": ids[-3:]}


def tenant_realm(cfg: config.Config, api_url: str) -> str:
    realm = env_get("GRAAL_MCP_REALM", cfg.env_file) if env_get("GRAAL_MCP_TENANT", cfg.env_file) in ("", TENANT) else ""
    if not realm:
        lu = httpx.get(f"{api_url}/tenants/{TENANT}", params={"attribute": "realm"}, timeout=10)
        realm = lu.text.strip().strip('"') if lu.status_code == 200 else TENANT
    return realm


def assign(ctx, cleanup: dict, role: str, type_principal: str, principal: str, resource: str, rid: str, permission: str) -> None:
    """Grants `role` if `permission` is missing, and notes it to remove it at the end."""
    if _permission_covered(permissions(ctx, resource, rid, type_principal, principal), permission):
        return
    a = ctx.api_seed.post("/assignments", "assignment", {"role_id": role, "principal_type": type_principal, "principal_id": principal,
                                                          "resource_type": resource, "resource_id": rid})
    cleanup["assignments"].append(a["id"])
    dire(f"   {type_principal} {principal}: role {role} set on {resource} {rid} ({permission} was missing; removed at the end)")


def tenant_principal(ctx, cfg: config.Config, api_url: str, cleanup: dict) -> tuple[str, Api, Provider]:
    realm = tenant_realm(cfg, api_url)
    word = os.environ.get("GRAAL_DEMO_PASSWORD", "")
    if word:
        f = Provider(lambda: user_token(cfg.kc_url, realm, "graal-ui", "claire", word))
        return "claire (user, GRAAL_DEMO_PASSWORD from the environment)", Api(api_url, TENANT, f), f
    item_name = f"poc-polaris-{secrets.token_hex(3)}"
    disposable_word = secrets.token_urlsafe(24) + "aA1-"
    created = ctx.api_seed.post("/users", "user", {"username": item_name, "firstname": "POC", "lastname": "Polaris",
                                                "email": f"{item_name}@{TENANT}.test", "password": disposable_word,
                                                "description": "proof 2 ADR 0087 (dev/k3d/polaris/poc-k3d.py), deleted at the end"})
    cleanup["user"] = created["id"]
    assign(ctx, cleanup, ROLE_TENANT_PRIVILEGED, "user", created["id"], "tenant", TENANT, "/datawarehouse/create")
    f = Provider(lambda: user_token(cfg.kc_url, realm, "graal-ui", item_name, disposable_word))
    return f"{item_name} (THROWAWAY user of the tenant, realm {realm}, Tenant Privileged)", Api(api_url, TENANT, f), f


def set_aside_row(f: str) -> bool:
    """An expected refusal of the registration: namespace without a tenant in THIS database, missing metadata."""
    return "without a tenant" in f or bool(re.search(r"Location does not exist|NoSuchKey|NotFoundException", f))


def main() -> int:
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    p.add_argument("--api", default="http://localhost:8195")
    p.add_argument("--wait-s", type=int, default=0, help="long run: wait before the 2nd write (960 = 16 min)")
    p.add_argument("--without-run", action="store_true")
    p.add_argument("--keep-job", action="store_true", help="do not delete the job created in energie-demo")
    args = p.parse_args()
    DATA.mkdir(parents=True, exist_ok=True)
    mode = (DATA / "mode-api").read_text().strip() if (DATA / "mode-api").exists() else "?"
    if mode != "register":
        raise SystemExit(f"graal-api is in '{mode}' mode: bring the stack back up (poc-k3d.sh down && up), criterion 1 starts from register mode")
    cfg = config.load(args.api, TENANT, None)
    ctx = build(cfg, Options(without_env=True), lambda _m: None)
    cleanup: dict = {"assignments": [], "user": None, "warehouse": None, "job": None, "layer": None}
    try:
        scenario(args, cfg, ctx, cleanup)
    except SystemExit as e:
        criterion("complete pass", False, f"interrupted: {e}")
    except Exception as e:  # noqa: BLE001 — the report must be written, and stack A restored to its state
        criterion("complete pass", False, f"interrupted: {type(e).__name__} {str(e)[:400]}")
    finally:
        # ── Restoring stack A ───────────────────────────────────────────────────────────────────
        # DELETE /jobs sweeps about ten Kubernetes types in series (measured on 2026-10-23: 7 to 8 min): long timeout.
        def cleanup_action(what: str, f) -> None:
            try:
                dire(f"== {what}: {f()}")
            except Exception as e:  # noqa: BLE001 — every cleanup step is attempted
                dire(f"== {what}: FAILED {type(e).__name__} {str(e)[:200]} — to be redone by hand")
        who = cleanup.get("qui")
        if who is not None:
            who._http.timeout = httpx.Timeout(1500)
        if cleanup["job"] and who is not None and not args.keep_job:
            cleanup_action(f"job {cleanup['job']['name']} deleted (HTTP)", lambda: who.delete("/jobs/" + cleanup["job"]["id"]))
        if cleanup["layer"] and who is not None:
            cleanup_action("iceberg layer (created by the synchronization of this pass) deleted (HTTP)", lambda: who.delete("/layers/" + cleanup["layer"]))
        if cleanup["warehouse"] and who is not None:
            cleanup_action("warehouse warehouse-polaris-poc deleted (HTTP)", lambda: who.delete("/datawarehouses/" + cleanup["warehouse"]))
        for aid in cleanup["assignments"]:
            cleanup_action(f"assignment {aid} removed", lambda aid=aid: delete_assignment(ctx, aid))
        if cleanup["user"]:
            cleanup_action("throwaway user deleted (HTTP)", lambda: ctx.api_seed.delete("/users/" + cleanup["user"]))
    ko = [r for r in results if not r[1]]
    dire(f"== {len(results) - len(ko)}/{len(results)} compliant" + (" — MISMATCHES: " + "; ".join(r[0] for r in ko) if ko else ""))
    output = DATA / f"criteria-{datetime.now():%Y%m%d-%H%M%S}.txt"
    output.write_text("\n".join(lines) + "\n")
    print(f"report: {output}")
    return 1 if ko else 0


def scenario(args, cfg, ctx, cleanup: dict) -> Api:
    port = args.api.rsplit(":", 1)[-1]
    container_spec = f"graal-api-local-{port}"
    pl_ip = (DATA / "polaris-ip").read_text().strip()
    who_name, who_id, kc_token = tenant_principal(ctx, cfg, args.api, cleanup)
    cleanup["qui"] = who_id
    dire(f"== proof 2 of ADR 0087 with graal-api ({args.api}, image {sh('docker', 'inspect', container_spec, '-f', '{{.Config.Image}}')}), "
         f"{datetime.now().isoformat(timespec='seconds')} — tenant {TENANT}: {who_name}")

    # ── Criterion 1: register ────────────────────────────────────────────────────────────────────
    before = int((DATA / "objects-before").read_text().strip())
    started = sh("docker", "inspect", container_spec, "-f", "{{.State.StartedAt}}")
    startup_time = datetime.fromisoformat(started[:19] + "+00:00").timestamp()
    jdbc = jdbc_k3d("select table_namespace || '.' || table_name from iceberg_tables where catalog_name = 'graal' order by 1").splitlines()
    dire(f"   k3d JDBC catalog: {len(jdbc)} table(s) — {', '.join(jdbc)[:300]}")
    reg = report(container_spec, startup_time, inverse=False)
    after = rgw_objects()
    set_aside_rows = [f for f in reg["failures"] if set_aside_row(f)]
    real_ones = [f for f in reg["failures"] if not set_aside_row(f)]
    criterion("1. register: tables of the JDBC of stack A registered in Polaris", reg["registered"] + reg["unchanged"] > 0 and not real_ones,
            f"{reg['registered']} registered, {reg['updated']} updated, {reg['unchanged']} unchanged, "
            f"{len(set_aside_rows)} discarded (without tenant in THIS database, or metadata missing from storage), failures {real_ones}")
    for f in set_aside_rows:
        dire("   discarded: " + f[:200])
    line = next((l for l in journal(container_spec, startup_time).splitlines() if "Polaris: registration from the JDBC catalog" in l), "")
    try:
        line = json.loads(line)["message"]
    except (ValueError, KeyError):
        pass
    criterion("1. graal-api log: 'Polaris: registration from the JDBC catalog'", bool(line), line[:160])
    criterion("1. no copy: bucket objects before graal-api = after the pass", before == after, f"{before} → {after}")
    two = report(container_spec, startup_time, inverse=False, after=1)
    criterion("1. replay: all unchanged (same metadata_location on both sides)",
            two["registered"] == 0 and two["updated"] == 0 and not [f for f in two["failures"] if not set_aside_row(f)],
            f"{two['unchanged']} unchanged, failures {[f[:300] for f in two['failures'] if not set_aside_row(f)]}")

    other_meta = jdbc_k3d(f"select metadata_location from iceberg_tables where table_namespace = '{OTHER_NS}' "
                          f"and table_name = '{TABLE}'")
    if not other_meta:
        raise SystemExit(f"{OTHER_NS}.{TABLE} missing from the k3d JDBC: the control of another tenant is absent")

    # The reference in jdbc mode (Trino of the k3d platform, JDBC catalog): what rest mode must return.
    # The POC warehouse: in jdbc mode, creating it runs `CREATE SCHEMA IF NOT EXISTS iceberg.t_energie_demo` on the
    # platform's Trino — the schema already exists in the k3d JDBC (iceberg_namespace_properties): nothing changes.
    ent = who_id.find("/datawarehouses", "datawarehouse", name="warehouse-polaris-poc")
    if not ent:
        ent = who_id.post("/datawarehouses", "datawarehouse", {"name": "warehouse-polaris-poc", "type": "managed", "options": {"type": "trino"},
                                                            "description": "proof 2 ADR 0087 (dev/k3d/polaris/poc-k3d.py), deleted at the end"})
        cleanup["warehouse"] = ent["id"]
    queries = {"count": f"SELECT count(*) FROM {TABLE}",
                "echantillon": f"SELECT * FROM {TABLE} ORDER BY 1, 2 LIMIT 5"}
    ref = {k: sql(who_id, ent["id"], q) for k, q in queries.items()}
    for k, (c, r) in ref.items():
        dire(f"   mode jdbc, {k} : {c} {str(lines_of(r))[:160] if c == 200 else str(r)[:200]}")
    jdbc_record = record(who_id, cleanup)
    dire(f"   jdbc mode, graal catalog record: {jdbc_record}")

    # The CONTROL of another tenant in Polaris: the namespace of `ml-demo` (tenant of ANOTHER database of
    # stack A, whose tables are in the shared k3d JDBC) set up under root with one of its tables
    # registered — Trino (principal `trino`, CATALOG_MANAGE_CONTENT) can read it; only the EXPLAIN check of
    # graal-api must refuse to let the tenant read it. Disposable Polaris database: nothing is set up outside the POC.
    root = root_token(args.api)
    c1, _ = polaris("POST", "/api/catalog/v1/graal/namespaces", root, {"namespace": [OTHER_NS]})
    c2, r2 = polaris("POST", f"/api/catalog/v1/graal/namespaces/{OTHER_NS}/register", root,
                     {"name": TABLE, "metadata-location": other_meta})
    dire(f"   control {OTHER_NS}.{TABLE} set under root in Polaris: namespace {c1}, register {c2} {'' if c2 == 200 else str(r2)[:200]}")

    # ── Criterion 2: rest mode ───────────────────────────────────────────────────────────────────
    api("rest")
    vu = {k: sql(who_id, ent["id"], q) for k, q in queries.items()}
    for k in queries:
        (c0, r0), (c1, r1) = ref[k], vu[k]
        criterion(f"2. rest: '{queries[k]}' by graal-api → Trino rest → Polaris → vended credentials, as in jdbc",
                c1 == 200 and c0 == 200 and lines_of(r1) == lines_of(r0),
                f"rest {c1} {str(lines_of(r1) if c1 == 200 else r1)[:160]} ; jdbc {c0}")
    c, r = sql(who_id, ent["id"], f"SELECT count(*) FROM iceberg.{OTHER_NS}.{TABLE}")
    criterion(f"2. rest: the table {OTHER_NS}.{TABLE}, readable by Trino, is refused to the tenant (EXPLAIN check, always active)",
            c in (400, 403), f"{c} {str(r)[:200]}")
    c, r = sql(who_id, ent["id"], "SELECT schema_name FROM iceberg.information_schema.schemata")
    dire(f"   rest, schemas seen by the tenant (information_schema): {c} {[x[0] for x in lines_of(r)] if c == 200 else str(r)[:200]}")
    c, r = sql(who_id, ent["id"], "SELECT current_user")
    dire(f"   rest, current_user (Trino) : {c} {lines_of(r)[:1] if c == 200 else str(r)[:160]}")
    rest_record = record(who_id, cleanup)
    criterion("2. rest: table record and history of the graal catalog read from Polaris, as in jdbc",
            rest_record.get("record") == 200 and rest_record.get("history") == 200 and rest_record.get("instantanes", 0) > 0
            and rest_record.get("ids") == jdbc_record.get("ids") and rest_record.get("columns") == jdbc_record.get("columns"),
            f"rest {rest_record} ; jdbc {jdbc_record}")

    # ── Criterion 3: a Keycloak token presented directly to Polaris ──────────────────────────────
    kc = kc_token()
    c1, _ = polaris("GET", "/api/catalog/v1/config?warehouse=graal", kc)
    c2, _ = polaris("GET", "/api/management/v1/principals", kc)
    criterion("3. Polaris refuses a Keycloak token of the tenant realm presented directly", c1 == 401 and c2 == 401,
            f"catalog {c1}, management {c2}")

    # ── Criterion 4: a PyIceberg run in graal-run, run token as credential ───────────────────────
    run_ok = None
    identity = None
    if not args.without_run:
        model = who_id.find("/jobs", "job", name=JOB_NAME) or next(
            (j for j in (who_id.entries("/jobs", "job") or []) if j.get("identity_id")), None)
        if not model:
            raise SystemExit("no job in energie-demo: run the seed (dev/seed) first")
        infra = who_id.find("/infrastructures", "infrastructure", name=INFRA_NAME)
        identity = model["identity_id"]
        assign(ctx, cleanup, CATALOG_CONTRIBUTOR, "client", identity, "tenant", TENANT, "/catalog/edit")
        if cleanup["user"]:
            assign(ctx, cleanup, ROLE_IDENTITY_USER, "user", cleanup["user"], "identity", identity, "/identity/use")
        env = {"PL_WAIT_S": str(args.wait_s), "PL_TABLE": TABLE_RUN, "PL_OTHER_NS": OTHER_NS, "PL_VOL_NS": "t_graal_admin",
               "PL_OTHER_METADATA": other_meta, "PL_MANAGEMENT_URL": f"http://{pl_ip}:8182/q/health"}
        script = (HERE / "jobs" / "job_polaris.py").read_bytes()
        digest = hashlib.sha256(script + json.dumps(env, sort_keys=True).encode()).hexdigest()[:8]
        item_name = f"job_polaris_{args.wait_s}_{digest}"
        job = who_id.find("/jobs", "job", name=item_name)
        if not job:
            code, body = _post_measurement_file(who_id, "/libraries", "blobmetadata", "job_polaris.py", script)
            if code not in (200, 201):
                raise SystemExit(f"POST /libraries : {code} {str(body)[:300]}")
            job = who_id.post(f"/projects/{model['project_id']}/jobs", "job", {
                "name": item_name, "description": "proof 2 ADR 0087: PyIceberg on Polaris, run token as credential",
                "identity_id": identity, "timeout_seconds": max(900, args.wait_s + 900), "max_retries": 0,
                "libraries": [{"type": "file", "key": body[0]["key"]}], "secrets": [],
                "options": {"type": "python", "file": "job_polaris.py", "instance_type": "Standard_Development_D1_v1", "env": env},
            })
            cleanup["job"] = job
        if cleanup["user"]:
            assign(ctx, cleanup, JOB_CONTRIBUTOR, "user", cleanup["user"], "job", job["id"], "/run/create")
        code, run = who_id.status("POST", f"/jobs/{job['id']}/runs", "jobrun", {"name": "proof 2 ADR 0087", "infrastructure_id": infra["id"]})
        if code not in (200, 201, 202):
            raise SystemExit(f"POST /jobs/{job['id']}/runs : {code} {str(run)[:300]}")
        t0, state = time.monotonic(), "?"
        while time.monotonic() - t0 < args.wait_s + 900:
            lu = who_id.get(f"/jobs/{job['id']}/runs/{run['id']}", "jobrun") or {}
            state = str(lu.get("status") or "?").lower()
            if state in TERMINAL_STATES:
                break
            time.sleep(10)
        log_run = sh("kubectl", "--context", "k3d-graal", "-n", "graal-run", "logs", "-l", f"graal.systems/run-id={run['id']}",
                     "--all-containers", "--tail", "300")
        proofs = [l for l in log_run.splitlines() if l.startswith("PROOF")]
        for l in proofs:
            dire("   " + l)
        if not proofs:
            dire("   (no PROOF line in the run log; end of log) " + log_run[-800:])
        run_ok = criterion(f"4. PyIceberg run of graal-run (waiting {args.wait_s} s) '{state}'",
                         state in ("complete", "completed") and bool(proofs) and not any("FAILED" in l for l in proofs),
                         f"{time.monotonic() - t0:.0f} s, run {run['id']}")
        red = [l for l in proofs if "RED" in l]
        criterion("4. RED criterion closed by Polaris (location under t_graal_admin/, register and read of an object of t_ml_demo)",
                bool(red) and all(l.startswith("PROOF ok") for l in red), f"{len(red)} attempt(s)")

    # ── Criterion 5: projected principals and roles ──────────────────────────────────────────────
    root = root_token(args.api)   # a 5-minute token: re-signed here
    c, body = polaris("GET", "/api/management/v1/principals", root)
    names = [x.get("name") for x in (body or {}).get("principals", [])] if isinstance(body, dict) else []
    dire(f"   Polaris principals ({c}): {names}")
    projected = {}
    for n in names:
        if n.startswith(f"{TENANT}~"):
            c2, r2 = polaris("GET", f"/api/management/v1/principals/{n}/principal-roles", root)
            projected[n] = sorted(x.get("name") for x in (r2 or {}).get("roles", [])) if isinstance(r2, dict) else [c2]
    dire(f"   principal roles of the principals of {TENANT}: {projected}")
    c3, r3 = polaris("GET", f"/api/management/v1/catalogs/graal/catalog-roles/{NS}__edit/grants", root)
    dire(f"   grants of the catalog role {NS}__edit ({c3}): {json.dumps(r3)[:400]}")
    expected_value = f"{TENANT}~{identity}" if identity else None
    ok5 = c == 200 and (expected_value in projected if expected_value else bool(projected)) and any(
        f"{NS}__edit" in r for r in projected.values()) and c3 == 200
    criterion("5. run principal and roles projected into Polaris (GET …/principals/<t>~<id>/principal-roles under root)", ok5,
            f"{expected_value} → {projected.get(expected_value) if expected_value else projected}")

    # Trino may have seen its token (10 min) expire during the run: it asks again with client_credentials.
    c, r = sql(who_id, ent["id"], queries["count"])
    criterion("2. rest: Trino still reads after the run (trino-catalog client token renewed)", c == 200, f"{c} {str(lines_of(r))[:80]}")

    # ── Criterion 6: rollback — reverse reconciliation to the JDBC catalog ────────────────────────
    if run_ok:
        t = api("reverse")
        inv = report(container_spec, t, inverse=True)
        criterion("6. reverse: the table written by the run after the switchover enters the JDBC catalog",
                (inv["registered"] + inv["updated"]) >= 1 and not [f for f in inv["failures"] if "without a tenant" not in f],
                json.dumps(inv, ensure_ascii=False))
        in_jdbc = jdbc_k3d(f"select metadata_location from iceberg_tables where table_namespace = '{NS}' and table_name = '{TABLE_RUN}'")
        dire(f"   k3d JDBC, {NS}.{TABLE_RUN}: {in_jdbc or 'absent'}")
        # The row added to the k3d JDBC points to the POC RGW: removed, the shared catalog stays clean — AFTER
        # taking graal-api out of reverse mode, otherwise its next pass puts it back (measured on 2026-10-23: row
        # deleted, then rewritten one minute later). poc-k3d.sh down removes it too, with graal-api stopped.
        api("register")
        dire("== cleanup of the k3d JDBC: " + jdbc_k3d(
            f"delete from iceberg_tables where table_namespace = '{NS}' and table_name in ('{TABLE_RUN}', 'vol_polaris_run', 'vol_polaris_register')"))
        criterion("6. run row removed from the k3d JDBC", not jdbc_k3d(
            f"select 1 from iceberg_tables where table_namespace = '{NS}' and table_name = '{TABLE_RUN}'"))

    # ── Criterion 7: footprint ──────────────────────────────────────────────────────────────────
    dire("== footprint (docker stats): " + sh("docker", "stats", "--no-stream", "--format", "{{.Name}} {{.CPUPerc}} {{.MemUsage}}",
                                                "pl-k3d-polaris", "pl-k3d-pg", "pl-k3d-trino", container_spec).replace("\n", " | "))

    return who_id


if __name__ == "__main__":
    raise SystemExit(main())
