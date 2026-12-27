# SPDX-License-Identifier: Apache-2.0
"""The seed objects, one per step: `apply` (idempotent), `verify` (nothing is created),
`delete` (what the seed created, and nothing else).

Each step talks to the contract (`api.py`) with the appropriate token:

- `ctx.api_admin`: MACHINE token `graal-seed` (realm `admin`), `X-Tenant: graal-admin` — tenants;
- `ctx.api_seed` : same token, `X-Tenant: <demo tenant>` — users and role assignments
  (a client of the `admin` realm assigns without check: `RoleManager.createRoleAssignment`);
- `ctx.api_user` : USER token of `claire` (`azp = graal-ui`) — everything that requires an
  owner (project, bucket, graph, job, experiment, application), otherwise `MISSING_OWNER`.

What is measured and not assumed is said in `State.detail`; what is disabled by decision is
`blocked` with the number of the workstream that must deliver (11: tenants and vault, 12: execution).
"""

from __future__ import annotations

import base64
import re
import time
from collections.abc import Callable
from dataclasses import dataclass, field
from pathlib import Path
from typing import Any
from urllib.parse import urlsplit

from . import data as d
from .api import Api, ApiError, FeatureDisabled
from .config import Config, env_get, env_set, env_unset
from .local_state import LocalState
from .keycloak import (
    Provider,
    TokenRejected,
    client_token,
    user_token,
    open_direct_grants,
    payload,
)
from .storage import Storage, md5_hex

SEED_DIR = Path(__file__).resolve().parent.parent

# Stable identifiers: idempotence rests on them (we search before creating).
USER_NAME = "claire"
ADMIN_NAME = "admin-demo"
PROJECT_NAME = "previsions"
GROUP_NAME = "data-team"
APPLICATION_NAME = "agent-mcp"
LAYER_NAME = "raw"
DATABASE_NAME = "energie_demo"
GRAPH_NAME = "previsions-conso-temperature"
JOB_NAME = "job_conso_temp"
EXPERIMENT_NAME = "previsions-conso"
INFRA_NAME = "ce-cluster"
IDENTITY_NAME = "previsions-runner"
# The label of a bucket that designates the project whose low-code runs receive its keys
# (backend: LowCodeCredentials.PROJECT_LABEL, fix/lowcode-definition-2).
PROJECT_LABEL = "graal.systems/project"
JOB_FILE = "job_conso_temp.py"
LABELS = {"graal.seed": "demo"}
# MARK: every object the seed creates carries it in its `description`, and `--reset` deletes ONLY
# what carries it. Measured reason (2026-09-25): the `energie-demo` tenant had been created by
# workstream 11; a trial `--reset` deleted THEIR `claire` user and attempted a
# `DELETE /tenants/energie-demo` (refused with 500). A seed that destroys what it did not create is a
# trap, not a tool. Objects that have `labels` in the contract additionally carry `graal.seed=demo`.
MARKER = "created by dev/seed"
# Objects seeded before 2026-12-23 carry the French mark: still recognized, never written.
MARKERS = (MARKER, "créé par dev/seed")


def has_marker(obj: dict[str, Any]) -> bool:
    """True if the seed created this object, according to the mark in its `description`."""
    return any(m in (obj.get("description") or "") for m in MARKERS)


YEARS = range(2019, 2027)

# Roles seeded by Liquibase (`graal` context, init-data-role.csv): FIXED identifiers.
ROLE_TENANT_ADMIN = "0000-0000-0000-0001"
ROLE_TENANT_PRIVILEGED = "0000-0000-0000-0002"
ROLE_PROJECT_CONTRIBUTOR = "0000-0000-0000-0005"
ROLE_BUCKET_OWNER = "0000-0000-0000-0020"
ROLE_BUCKET_CONTRIBUTOR = "0000-0000-0000-0021"
ROLE_BUCKET_READER = "0000-0000-0000-0022"
ROLE_SECRET_READER = "0000-0000-0000-0016"
ROLE_JOB_READER = "0000-0000-0000-0010"
ROLE_INFRASTRUCTURE_READER = "0000-0000-0000-0013"
ROLE_WORKFLOW_OWNER = "0000-0000-0000-0023"
# R2.4 (`graal` context, update-0.8-data-role.csv): `/audit/read`, evaluated on the TENANT.
ROLE_AUDIT_READER = "0000-0000-0000-0050"
# `/catalog/read` (debt 55, 2026-10-02): since catalog RBAC, a layer is only listed
# to those who can read it — the MCP agent's `list_catalog` returned an empty catalog.
ROLE_CATALOG_READER = "0000-0000-0000-0049"
# `/identity/use` on ONE identity (iam-updates-1.2, security review of 2026-10-02): set this
# identity on a job. Without it, the MCP agent's `create_job` returns 400 IDENTITY_NOT_USABLE.
ROLE_IDENTITY_USER = "0000-0000-0000-0051"


@dataclass
class StepState:
    status: str  # ok | absent | blocked | failed | skipped
    detail: str = ""
    blocked_by: str = ""

    @classmethod
    def ok(cls, detail: str = "") -> StepState:
        return cls("ok", detail)

    @classmethod
    def absent(cls, detail: str = "") -> StepState:
        return cls("absent", detail)

    @classmethod
    def blocked(cls, by: str, detail: str = "") -> StepState:
        return cls("blocked", detail, by)

    @classmethod
    def failure(cls, detail: str) -> StepState:
        return cls("failed", detail)

    @classmethod
    def skip(cls, detail: str) -> StepState:
        return cls("skipped", detail)


class StepFailure(RuntimeError):
    """A step cannot continue and can say why (missing data, missing password…)."""


@dataclass
class Options:
    without_data: bool = False
    keep_data: bool = False
    without_csv: bool = False
    open_grant: bool = False
    # Seed of an environment OTHER than stack A (k3d…): nothing is read or written for the MCP agent
    # in dev/.env. Without it, seeding k3d replaced GRAAL_MCP_CLIENT_ID/SECRET/REALM/TENANT and
    # GRAAL_MCP_IDENTITY_ID of STACK A with those of k3d (measured on 2026-10-03).
    without_env: bool = False
    # Writing to dev/.env while --api is NOT stack A: refused without it (env_guard).
    force_env: bool = False
    measure_run: bool = False
    reset_tenant: bool = False
    reset_force: bool = False
    kubeconfig: Path | None = None
    k8s_context: str = ""
    in_cluster: bool = False


@dataclass
class Context:
    cfg: Config
    options: Options
    journal: Callable[[str], None]
    storage: Storage
    api_admin: Api
    api_seed: Api
    _api_user: Api | None = None
    _api_admin_user: Api | None = None
    ids: dict[str, Any] = field(default_factory=dict)
    local_state: LocalState | None = None

    @property
    def api_user(self) -> Api:
        if self._api_user is None:
            self._api_user = _user_api(self)
        return self._api_user

    @property
    def api_admin_user(self) -> Api:
        """USER token of `admin-demo` (Tenant Administrator).

        It exists because some objects are ADMINISTRATION gestures of the tenant, not
        contributor gestures — and a MACHINE token cannot perform them either:
        every creation requires an owner, and an Application is not one
        (`400 MISSING_OWNER`, measured on 2026-09-26). The bucket is the first case.
        """
        # Trial mode: platform-admin plays claire AND admin-demo — there is no `admin-demo` in the
        # `admin` realm, and asking for its token with the platform-admin password returns
        # `invalid_grant` (measured in web-live CI on 2026-09-29).
        if self.cfg.trial_mode:
            return self.api_user
        if self._api_admin_user is None:
            self._api_admin_user = _user_api(self, user=ADMIN_NAME)
        return self._api_admin_user


def build(cfg: Config, options: Options, journal: Callable[[str], None]) -> Context:
    seed_token = Provider(
        lambda: client_token(
            cfg.kc_url, cfg.admin_realm, cfg.seed_client_id, cfg.seed_client_secret
        )
    )
    return Context(
        cfg=cfg,
        options=options,
        journal=journal,
        storage=Storage(cfg.s3_endpoint, cfg.s3_access_key, cfg.s3_secret_key),
        api_admin=Api(cfg.api_url, cfg.admin_tenant, seed_token),
        api_seed=Api(cfg.api_url, cfg.tenant, seed_token),
        local_state=LocalState(cfg.data_dir / f"seed-etat-{cfg.tenant}.json"),
    )


# ── "is it ours?": no object is deleted without a positive answer ───────────────────────────────────
def record_note(ctx: Context, category: str, obj: dict) -> dict:
    """Notes the id of an object CREATED by the seed in the local cache (`dev/data/seed-etat-<tenant>.json`).

    The MARK in `description` is not enough: `GET /users` returns `description: null` (the backend does not
    persist it), and above all an object found by NAME may belong to someone else. Measured on
    2026-09-26: the `previsions` project of the trial tenant of workstream 11 was found by name then
    deleted by `--reset`. Since then, `--reset` only deletes what `is_ours` recognizes."""
    if ctx.local_state and obj.get("id"):
        ctx.local_state.add(category, obj["id"])
    return obj


def is_ours(ctx: Context, category: str, obj: dict) -> bool:
    """True if the seed created this object: mark in `description`, or id in the local cache.

    `--reset-force` answers yes to everything: to be used only on a trial tenant one is sure of
    (objects created before the cache existed, for example). It does NOT lift the protection of the
    tenant itself, which remains conditional on `--reset-tenant` AND on the mark."""
    if ctx.options.reset_force:
        return True
    if has_marker(obj):
        return True
    return ctx.local_state is not None and str(obj.get("id")) in ctx.local_state.list_items(category)


def forget(ctx: Context, category: str, obj: dict) -> None:
    if ctx.local_state and obj.get("id"):
        ctx.local_state.discard(category, obj["id"])


def spared(object_name: str, what: str) -> StepState:
    return StepState.skip(f"{what} NOT created by the seed ({object_name}): kept")


# ── role assignments: existence via GET /permissions, deletion via the local cache ─────────────────
def permissions(
    ctx: Context, resource: str, rid: str, type_principal: str, principal: str
) -> list[str]:
    """EFFECTIVE permissions of a principal on a resource: the RBAC view, not an assumption."""
    response = ctx.api_seed.query_text(
        "GET",
        "/permissions",
        params={
            "resource_type": resource,
            "resource_id": rid,
            "principal_type": type_principal,
            "principal_id": principal,
        },
    )
    if response.status_code != 200:
        raise ApiError("GET", "/permissions", response.status_code, response.text[:200])
    return list(response.json())


def _permission_covered(grants: list[str], permission: str) -> bool:
    """Replicates `AbstractRbacService.checkPermissions` (backend, `shared/rbac-security`): `permission`
    is covered if it is present as is, or if a `/xxx/*` prefix covers it.

    Serves NOT to confuse "the principal has some permission on the resource" (what
    `assign` does, below) with "the principal has THIS permission". The difference is real:
    `GET /permissions` on a resource ALSO returns, in the database, any permission of a role assigned
    at `tenant` level (`findPermissionsForPrincipalAndResource`, `… or (resource_type = 'tenant'
    and resource_id = :tenant_id)`), whatever the type of the queried resource. Measured on
    2026-09-28: `claire` (Tenant Privileged, tenant-wide) brings up `/job/*`, `/user/*`,
    `/project/*`… on a `resource_type=bucket` query — never `/bucket/*` nor `/bucket/read`."""
    for p in grants:
        if p.endswith("*"):
            if permission.startswith(p[:-2]):
                return True
        elif p == permission:
            return True
    return False


def assign(
    ctx: Context, role: str, type_principal: str, principal: str, resource: str, rid: str
) -> bool:
    """Makes the assignment if the principal has no permission on the resource yet. Returns True if made."""
    if permissions(ctx, resource, rid, type_principal, principal):
        return False
    created = ctx.api_seed.post(
        "/assignments",
        "assignment",
        {
            "role_id": role,
            "principal_type": type_principal,
            "principal_id": principal,
            "resource_type": resource,
            "resource_id": rid,
        },
    )
    if ctx.local_state and created.get("id"):
        ctx.local_state.add("assignments", created["id"])
    return True


def assign_if_permission_missing(
    ctx: Context,
    role: str,
    type_principal: str,
    principal: str,
    resource: str,
    rid: str,
    permission: str,
) -> bool:
    """Like `assign`, but checks THE precise permission (`_permission_covered`), not "some
    permission". Needed for a principal that also carries a tenant-wide role
    (Tenant Administrator, Tenant Privileged): `assign` would believe it already provided on ANY
    resource, without ever setting the precise role requested (bucket energie-demo, debt 22)."""
    if _permission_covered(
        permissions(ctx, resource, rid, type_principal, principal), permission
    ):
        return False
    created = ctx.api_seed.post(
        "/assignments",
        "assignment",
        {
            "role_id": role,
            "principal_type": type_principal,
            "principal_id": principal,
            "resource_type": resource,
            "resource_id": rid,
        },
    )
    if ctx.local_state and created.get("id"):
        ctx.local_state.add("assignments", created["id"])
    return True


def delete_assignment(ctx: Context, aid: str) -> bool:
    """`DELETE /assignments/{id}` DELETES the row but answers 404 `ASSIGNMENT_NOT_FOUND` (measured on
    2026-09-25: GET 200 → DELETE 404 → GET 404; `deleteRoleAssignment` returns `Mono<Void>`, the handler
    switches to `switchIfEmpty`). So we do not trust the code: we read back. Returns True if the row is gone."""
    ctx.api_seed.query_text("DELETE", f"/assignments/{aid}")
    code, _ = ctx.api_seed.status("GET", f"/assignments/{aid}", "assignment")
    if ctx.local_state:
        ctx.local_state.discard("assignments", aid)
    return code == 404


def unassign(
    ctx: Context, principal: str, resource: str, rid: str, role: str | None = None
) -> tuple[int, str]:
    """Deletes the assignments of a principal on a resource — of ONE role only if `role` is
    given: through the enumeration when it answers, otherwise through the local cache. Returns (number deleted, note)."""
    deleted = 0
    response = ctx.api_seed.query_text(
        "GET",
        "/assignments",
        "roleprincipalassignment",
        params={"resource_type": resource, "resource_id": rid},
    )
    if response.status_code == 200:
        for a in response.json():
            same_role = role in (None, a["assignment"].get("role_id"))
            if a["assignment"]["principal_id"] == principal and same_role:
                deleted += delete_assignment(ctx, a["assignment"]["id"])
        return deleted, ""
    # Broken enumeration (400 "Unknown principal type client"): we fall back on the cache.
    if not ctx.local_state:
        return 0, "enumeration unavailable and no cache: orphan assignments possible"
    for aid in ctx.local_state.list_items("assignments"):
        code, body = ctx.api_seed.status("GET", f"/assignments/{aid}", "assignment")
        if code == 404:
            ctx.local_state.discard("assignments", aid)
            continue
        if (
            code == 200
            and isinstance(body, dict)
            and body.get("principal_id") == principal
            and role in (None, body.get("role_id"))
        ):
            deleted += delete_assignment(ctx, aid)
    return deleted, f"enumeration → {response.status_code}, local cache used"


PILE_A_API = "http://localhost:8080"
_LOCAL = {"localhost", "127.0.0.1", "::1"}


def _target(url: str) -> tuple[str, str, int | None]:
    chunks = urlsplit(url.strip().rstrip("/"))
    host_name = (chunks.hostname or "").lower()
    return (chunks.scheme, "localhost" if host_name in _LOCAL else host_name, chunks.port)


def env_guard(ctx: Context) -> None:
    """dev/.env is that of STACK A: write to it only if --api targets it.

    On 2026-10-03, the seed run against k3d replaced the stack A MCP agent with that of k3d.
    The stack A API: `GRAAL_PILE_A_API` (environment or dev/.env), otherwise the seed default.
    `--without-env` writes nothing; `--force-env` takes responsibility for writing elsewhere.
    """
    if ctx.options.force_env:
        return
    pile_a = env_get("GRAAL_PILE_A_API", ctx.cfg.env_file) or PILE_A_API
    if _target(ctx.cfg.api_url) != _target(pile_a):
        raise StepFailure(
            f"write to dev/.env refused: --api {ctx.cfg.api_url} is not stack A ({pile_a}). "
            "Another environment: --without-env; write anyway: --force-env"
        )


def _env_agent(ctx: Context, key_name: str) -> str:
    """A key of the MCP agent in dev/.env; empty under `--without-env` (other environment)."""
    return "" if ctx.options.without_env else env_get(key_name, ctx.cfg.env_file)


def principal_agent(ctx: Context) -> tuple[str, str] | None:
    """("client", id) of the agent-mcp application, or None. An Application is only listed to its
    owner (claire): under another user, the configured id (GRAAL_MCP_CLIENT_ID) is used."""
    application = ctx.api_user.find("/applications", "application", name=APPLICATION_NAME)
    if application:
        return ("client", application["id"])
    configure = _env_agent(ctx, "GRAAL_MCP_CLIENT_ID")
    return ("client", configure) if configure else None


def _user_api(ctx: Context, user: str | None = None) -> Api:
    """User token: `claire` on the tenant realm, or `platform-admin` in trial mode."""
    cfg = ctx.cfg
    if cfg.trial_mode:
        realm, user, password = (
            cfg.admin_realm,
            user or "platform-admin",
            cfg.platform_admin_password,
        )
        if not password:
            raise StepFailure(
                "PLATFORM_ADMIN_PASSWORD missing from dev/.env → dev/keycloak/bootstrap.sh"
            )
    else:
        # GRAAL_SEED_USER: who holds the USER token. Default `claire`, as in the scenario.
        # Useful when `claire` already exists with a password nobody knows (tenant created by
        # another workstream): the user path is then measured with `admin-demo`, created by the seed.
        realm = ctx.ids.get("realm", "")
        user = (
            user or env_get("GRAAL_SEED_USER", cfg.env_file) or USER_NAME
        )
        password = cfg.demo_password
        if not realm:
            raise StepFailure("tenant realm unknown: the tenant step did not succeed")
        if not password:
            raise StepFailure(
                "GRAAL_DEMO_PASSWORD missing from the environment: claire's password comes from there"
            )

    def factory() -> str:
        try:
            return user_token(cfg.kc_url, realm, "graal-ui", user, password)
        except TokenRejected as e:
            if e.error_text == "unauthorized_client" and ctx.options.open_grant:
                ctx.journal(
                    f"password grant closed on {realm}/graal-ui: opening it (DEV ONLY, --open-grant)"
                )
                open_direct_grants(
                    cfg.kc_url, cfg.kc_admin_username, cfg.kc_admin_password, realm, "graal-ui"
                )
                return user_token(cfg.kc_url, realm, "graal-ui", user, password)
            raise

    provider = Provider(factory)
    token = provider()
    charge = payload(token)
    if charge.get("azp") != "graal-ui":
        raise StepFailure(
            f"the token of {user} carries azp={charge.get('azp')}: this is not a user token"
        )
    ctx.journal(f"user token: {user}@{realm} (azp=graal-ui)")
    return Api(cfg.api_url, cfg.tenant, provider)


# ── step foundation ───────────────────────────────────────────────────────────────────────────────
class Step:
    # Its first word is the step name that `--steps` selects (prefix match).
    item_name = ""
    depends_on_tenant = True

    def verify(self, ctx: Context) -> StepState:
        raise NotImplementedError

    def apply(self, ctx: Context) -> StepState:
        raise NotImplementedError

    def delete(self, ctx: Context) -> StepState:
        raise NotImplementedError


# ── 1. S3 data ────────────────────────────────────────────────────────────────────────────────────
class DataStep(Step):
    item_name = "data S3 (raw/, curated/ empty)"
    depends_on_tenant = False

    @staticmethod
    def _expected_keys() -> list[str]:
        return [f"raw/eco2mix/year={an}/data.parquet" for an in YEARS] + [
            f"raw/temperature/year={an}/data.parquet" for an in YEARS
        ]

    def verify(self, ctx: Context) -> StepState:
        if ctx.options.without_data:
            return StepState.skip("--without-data")
        st, bucket = ctx.storage, ctx.cfg.bucket
        if not st.bucket_exists(bucket):
            return StepState.absent(f"bucket s3://{bucket} missing")
        present = {o.key_name: o for o in st.list_items(bucket, "raw/")}
        missing_ones = [c for c in self._expected_keys() if c not in present]
        curated = st.list_items(bucket, "curated/")
        size = sum(o.size for o in present.values())
        if missing_ones:
            return StepState.absent(
                f"{len(missing_ones)} object(s) missing under raw/ (e.g. {missing_ones[0]})"
            )
        if curated:
            return StepState.absent(
                f"curated/ contains {len(curated)} object(s): the demo must start from empty"
            )
        return StepState.ok(
            f"{len(present)} objects under raw/ ({size / 2**20:.1f} MiB), curated/ empty"
        )

    def apply(self, ctx: Context) -> StepState:
        if ctx.options.without_data:
            return StepState.skip("--without-data")
        cfg, st, bucket = ctx.cfg, ctx.storage, ctx.cfg.bucket
        t0 = time.monotonic()
        if not st.bucket_exists(bucket):
            st.make_bucket(bucket)
            ctx.journal(f"bucket s3://{bucket} created on {cfg.s3_endpoint}")
        eco_files = sorted(cfg.data_dir.glob("eco2mix-regional-cons-def/year=*/data.parquet"))
        temp_files = sorted(
            cfg.data_dir.glob("temperature-quotidienne-regionale/year=*/data.parquet")
        )
        if not eco_files or not temp_files:
            raise StepFailure(
                f"local data missing in {cfg.data_dir}: "
                "uv run dev/demo-data/fetch.py --start-year 2019 --end-year 2026 (≈4 min)"
            )
        sent_items = 0
        byte_count = 0
        # éCO2mix: concatenate EVERYTHING before aggregating (trap 3: the ODRÉ files are split on UTC).
        eco = d.concatener([d.read_parquet(f) for f in eco_files])
        day, report = d.preparer_eco2mix(eco)
        ctx.journal(
            f"éCO2mix: {report.input_rows} rows → {report.output_rows} days×regions; "
            f"ND={report.wind_nd}, nature duplicates={report.duplicates_by_kind}, "
            f"rows that would change day in UTC={report.rows_changing_day_if_utc}, "
            f"natures={report.natures}, coverage {report.coverage[0]} → {report.coverage[1]}"
        )
        for an, table in d.partition_by_year(day).items():
            file_content = d.as_parquet(table)
            sent, _ = st.upload(bucket, f"raw/eco2mix/year={an}/data.parquet", file_content)
            sent_items += sent
            byte_count += len(file_content)
        temp = d.concatener([d.read_parquet(f) for f in temp_files])
        temperature, report_t = d.prepare_temperature(temp)
        ctx.journal(
            f"temperatures: {report_t.input_rows} rows → {report_t.output_rows}; "
            f"coverage {report_t.coverage[0]} → {report_t.coverage[1]}"
        )
        for an, table in d.partition_by_year(temperature).items():
            file_content = d.as_parquet(table)
            sent, _ = st.upload(bucket, f"raw/temperature/year={an}/data.parquet", file_content)
            sent_items += sent
            byte_count += len(file_content)
        csv = cfg.data_dir / "eco2mix-regional-cons-def/raw/eco2mix-regional-cons-def-2025.csv"
        if csv.is_file() and not ctx.options.without_csv:
            file_content = csv.read_bytes()
            raw = d.read_raw_csv(
                file_content
            )  # trap 1: we check that it reads, we upload it as is
            d.cast_wind(raw)  # trap 2: and that ND is handled
            sent, _ = st.upload(bucket, f"raw/eco2mix-brut/{csv.name}", file_content)
            sent_items += sent
            byte_count += len(file_content)
        purges = st.delete_prefix(bucket, "curated/")
        ctx.ids["coverage"] = {"eco2mix": report.coverage, "temperature": report_t.coverage}
        ctx.ids["data_report"] = {"eco2mix": report, "temperature": report_t}
        return StepState.ok(
            f"{sent_items} object(s) sent, {byte_count / 2**20:.1f} MiB in total, curated/ purged ({purges}) "
            f"in {time.monotonic() - t0:.1f}s"
        )

    def delete(self, ctx: Context) -> StepState:
        if ctx.options.without_data or ctx.options.keep_data:
            return StepState.skip("data kept")
        st, bucket = ctx.storage, ctx.cfg.bucket
        if not st.bucket_exists(bucket):
            return StepState.absent("bucket already absent")
        n = st.delete_prefix(bucket, "raw/") + st.delete_prefix(bucket, "curated/")
        remaining_items = st.list_items(bucket)
        if remaining_items:
            return StepState.ok(
                f"{n} object(s) deleted; bucket kept ({len(remaining_items)} object(s) not belonging to the seed)"
            )
        st.remove_bucket(bucket)
        return StepState.ok(f"{n} object(s) and the bucket deleted")


# ── 2. tenant ──────────────────────────────────────────────────────────────────────────────────
class TenantStep(Step):
    item_name = "tenant"
    depends_on_tenant = False

    def _find(self, ctx: Context) -> dict | None:
        return ctx.api_admin.find("/tenants", "tenant", id=ctx.cfg.tenant)

    def verify(self, ctx: Context) -> StepState:
        tenant_name = self._find(ctx)
        if not tenant_name:
            return StepState.absent(f"tenant {ctx.cfg.tenant} missing from GET /tenants")
        ctx.ids["realm"] = tenant_name.get("realm", "")
        return StepState.ok(f"{ctx.cfg.tenant} (realm {ctx.ids['realm']})")

    def apply(self, ctx: Context) -> StepState:
        state = self.verify(ctx)
        if state.status == "ok":
            return state
        if ctx.cfg.trial_mode:
            return StepState.failure(
                "the platform tenant should exist: the Liquibase seed (graal context) has not run"
            )
        try:
            created = ctx.api_admin.post(
                "/tenants",
                "tenant",
                {
                    "id": ctx.cfg.tenant,
                    "name": "Energy demo",
                    "email": f"contact@{ctx.cfg.tenant}.test",
                    "description": f"graal demonstration tenant (scenario v0) — {MARKER}",
                },
            )
        except FeatureDisabled as e:
            # 501 tenant-secret-store: a tenant's S3 credentials no longer have a vault (J2 §4bis).
            return StepState.blocked("11", f"POST /tenants → 501 {e.code} : {e.message}")
        ctx.ids["realm"] = created.get("realm", "")
        return StepState.ok(f"{ctx.cfg.tenant} created (realm {ctx.ids['realm']})")

    def delete(self, ctx: Context) -> StepState:
        if ctx.cfg.trial_mode:
            return StepState.skip("never the platform tenant")
        tenant_name = self._find(ctx)
        if not tenant_name:
            return StepState.absent("already absent")
        if not has_marker(tenant_name):
            return StepState.skip(
                f"tenant {ctx.cfg.tenant} NOT created by the seed (description without '{MARKER}'): kept"
            )
        if not ctx.options.reset_tenant:
            return StepState.skip(
                "tenant kept (--reset-tenant to delete it with its realm)"
            )
        code = ctx.api_admin.delete(f"/tenants/{ctx.cfg.tenant}")
        return StepState.ok(f"DELETE /tenants/{ctx.cfg.tenant} → {code}")


# ── 3. users and roles ────────────────────────────────────────────────────────────────────────────
class TrialStorageStep(Step):
    """Trial mode: the platform tenant receives library storage.

    The Liquibase seed creates `graal-admin` without any `libraries-blob-storage-*` key: the code of a job
    is never attached to it and act 4 fails. `POST /tenants/{id}/storage` (9e27385b, reserved to
    the platform administrator) creates the bucket, seals the credentials (ADR 0015) and returns the
    redacted tenant. Never through a PATCH, which would write the secrets in cleartext. Outside trial mode:
    irrelevant, `POST /tenants` already provisions the storage of the demo tenant.
    """

    item_name = "storage of the platform tenant (trial mode)"
    depends_on_tenant = False
    BUCKET_KEY = "libraries-blob-storage-bucket"

    def _bucket(self, ctx: Context) -> str:
        tenant_name = ctx.api_admin.find("/tenants", "tenant", id=ctx.cfg.tenant) or {}
        return str((tenant_name.get("metadata") or {}).get(self.BUCKET_KEY) or "")

    def verify(self, ctx: Context) -> StepState:
        if not ctx.cfg.trial_mode:
            return StepState.skip("outside trial mode: POST /tenants provisions the storage")
        bucket = self._bucket(ctx)
        if not bucket:
            return StepState.absent(f"{ctx.cfg.tenant} without {self.BUCKET_KEY}")
        return StepState.ok(f"bucket {bucket}")

    def apply(self, ctx: Context) -> StepState:
        state = self.verify(ctx)
        if state.status in ("ok", "skipped"):
            return state
        tenant_name = ctx.api_admin.post(f"/tenants/{ctx.cfg.tenant}/storage", "tenant", None)
        bucket = str((tenant_name.get("metadata") or {}).get(self.BUCKET_KEY) or "")
        if not bucket:
            return StepState.failure(f"POST /tenants/{ctx.cfg.tenant}/storage did not set {self.BUCKET_KEY}")
        return StepState.ok(f"POST /tenants/{ctx.cfg.tenant}/storage → bucket {bucket}")

    def delete(self, ctx: Context) -> StepState:
        return StepState.skip("the storage of the platform tenant is never removed by the seed")


class UsersStep(Step):
    item_name = "users claire + admin-demo, roles"
    WORKFLOW_CREATE = "/workflow/create"

    EXPECTED_SET = (
        (USER_NAME, "Claire", "Dupont", f"data engineer — {MARKER}"),
        (ADMIN_NAME, "Admin", "Demo", f"tenant administrator — {MARKER}"),
    )

    @staticmethod
    def _wanted_roles(ctx: Context) -> list[tuple[str, str, str, str]]:
        """(user, role, resource type, resource id)."""
        tenant = ctx.cfg.tenant
        return [
            (USER_NAME, ROLE_TENANT_PRIVILEGED, "tenant", tenant),
            (
                USER_NAME,
                ROLE_BUCKET_OWNER,
                "bucket",
                tenant,
            ),  # `/bucket/edit` at tenant level
            (ADMIN_NAME, ROLE_TENANT_ADMIN, "tenant", tenant),
        ]

    def _users(self, ctx: Context) -> dict[str, dict]:
        return {u["username"]: u for u in ctx.api_seed.entries("/users", "user") if u.get("username")}

    # TRIAL MODE: platform-admin plays claire AND admin-demo, so it holds Tenant Administrator on the
    # administration tenant. This was set BY HAND on the workstation database (2026-09-25, J3-13) and
    # never replayed: on a new database (web-live CI, R1.4), the console's live specs found
    # a disabled "Create" button and an empty `GET /permissions`.
    PLATFORM = "platform-admin"

    def _platform(self, ctx: Context) -> dict | None:
        # NOT `GET /users`: platform-admin lives in the `admin` realm without a user row of the
        # tenant (measured in CI: absent from the list, but owner of the project it creates). `GET /me`
        # with ITS token returns the identifier that RBAC evaluates.
        me = ctx.api_user.get("/me", "user")
        return me if isinstance(me, dict) and me.get("id") else None

    def _check_trial(self, ctx: Context) -> StepState:
        admin = self._platform(ctx)
        if not admin:
            return StepState.absent(f"{self.PLATFORM}: GET /me without identifier")
        if not permissions(ctx, "tenant", ctx.cfg.tenant, "user", admin["id"]):
            return StepState.absent(f"{self.PLATFORM} without permission on tenant {ctx.cfg.tenant}")
        return StepState.ok(f"trial mode: {self.PLATFORM} plays claire, Tenant Administrator on {ctx.cfg.tenant}")

    def verify(self, ctx: Context) -> StepState:
        if ctx.cfg.trial_mode:
            return self._check_trial(ctx)
        existing_items = self._users(ctx)
        missing = [item_name for item_name, *_ in self.EXPECTED_SET if item_name not in existing_items]
        if missing:
            return StepState.absent(f"missing user(s): {missing}")
        for item_name, *_ in self.EXPECTED_SET:
            ctx.ids[f"user:{item_name}"] = existing_items[item_name]["id"]
        missing_roles = [
            f"{u}@{typ}"
            for u, _role, typ, rid in self._wanted_roles(ctx)
            if not permissions(ctx, typ, rid, "user", existing_items[u]["id"])
        ]
        if missing_roles:
            return StepState.absent(f"missing assignment(s): {missing_roles}")
        if not _permission_covered(
            permissions(ctx, "tenant", ctx.cfg.tenant, "user", existing_items[USER_NAME]["id"]), self.WORKFLOW_CREATE
        ):
            return StepState.absent(f"{USER_NAME} without {self.WORKFLOW_CREATE} on the tenant")
        return StepState.ok(
            f"{', '.join(n for n, *_ in self.EXPECTED_SET)} + {len(self._wanted_roles(ctx))} assignments"
        )

    def apply(self, ctx: Context) -> StepState:
        if ctx.cfg.trial_mode:
            admin = self._platform(ctx)
            if not admin:
                return StepState.absent(f"{self.PLATFORM}: GET /me without identifier")
            pose = assign(ctx, ROLE_TENANT_ADMIN, "user", admin["id"], "tenant", ctx.cfg.tenant)
            state = self._check_trial(ctx)
            return StepState.ok(f"{state.detail} ({'set' if pose else 'already there'})") if state.status == "ok" else state
        if not ctx.cfg.demo_password:
            raise StepFailure(
                "GRAAL_DEMO_PASSWORD missing from the environment (password of claire and admin-demo)"
            )
        existing_items = self._users(ctx)
        created_items = []
        for item_name, first_name, family, description in self.EXPECTED_SET:
            if item_name in existing_items:
                ctx.ids[f"user:{item_name}"] = existing_items[item_name]["id"]
                continue
            created = ctx.api_seed.post(
                "/users",
                "user",
                {
                    "username": item_name,
                    "firstname": first_name,
                    "lastname": family,
                    "email": f"{item_name}@{ctx.cfg.tenant}.test",
                    "description": description,
                    "password": ctx.cfg.demo_password,
                },
            )
            ctx.ids[f"user:{item_name}"] = created["id"]
            # `GET /users` returns `description: null` (measured 2026-09-25: the backend does not persist it),
            # so the MARK is not enough for a user: we note its id in the local cache.
            record_note(ctx, "users", created)
            created_items.append(item_name)
        assigned_count = 0
        for u, role, typ, rid in self._wanted_roles(ctx):
            assigned_count += assign(ctx, role, "user", ctx.ids[f"user:{u}"], typ, rid)
        # Workflow Owner on the TENANT: that is where createWorkflow checks /workflow/create, and
        # Tenant Privileged carries /job/* but NO /workflow/* permission (catalog of 2026-10-01).
        # `assign` sets nothing when claire already has ONE permission on the resource — which is the
        # case (Tenant Privileged): so we target the precise permission.
        assigned_count += assign_if_permission_missing(
            ctx, ROLE_WORKFLOW_OWNER, "user", ctx.ids[f"user:{USER_NAME}"],
            "tenant", ctx.cfg.tenant, self.WORKFLOW_CREATE,
        )
        return StepState.ok(f"created: {created_items or 'none (already there)'}; {assigned_count} assignment(s) set")

    def delete(self, ctx: Context) -> StepState:
        if ctx.cfg.trial_mode:
            return StepState.skip("trial mode")
        existing_items = self._users(ctx)
        deleted = []
        spared_items = []
        for item_name, *_ in self.EXPECTED_SET:
            if item_name not in existing_items:
                continue
            uid = existing_items[item_name]["id"]
            if not is_ours(ctx, "users", existing_items[item_name]):
                # A namesake created by someone else (workstream 11, console, main) is not ours.
                spared_items.append(item_name)
                continue
            for _, _role, typ, rid in self._wanted_roles(ctx):
                unassign(ctx, uid, typ, rid)
            ctx.api_seed.delete(f"/users/{uid}")
            forget(ctx, "users", existing_items[item_name])
            deleted.append(item_name)
        note = f"; spared because without the '{MARKER}' mark: {spared_items}" if spared_items else ""
        if not deleted:
            return StepState.absent(f"already absent{note}")
        return StepState.ok(f"deleted: {deleted}{note}")


# ── 4. project ─────────────────────────────────────────────────────────────────────────────────────
class ProjectStep(Step):
    item_name = "project previsions (created by claire)"

    def _find(self, ctx: Context) -> dict | None:
        return ctx.api_user.find("/projects", "project", name=PROJECT_NAME)

    def verify(self, ctx: Context) -> StepState:
        project = self._find(ctx)
        if not project:
            return StepState.absent("previsions project missing from GET /projects")
        ctx.ids["project"] = project["id"]
        return StepState.ok(f"{project['id']} (owner {project.get('owner', '?')})")

    def apply(self, ctx: Context) -> StepState:
        state = self.verify(ctx)
        if state.status == "ok":
            return state
        project = ctx.api_user.post(
            "/projects",
            "project",
            {
                "name": PROJECT_NAME,
                "description": (
                    f"Forecast of regional consumption from temperature (demo) — {MARKER}"
                ),
                "labels": LABELS,
            },
        )
        record_note(ctx, "projects", project)
        ctx.ids["project"] = project["id"]
        return StepState.ok(f"created: {project['id']} (owner {project.get('owner', '?')})")

    def delete(self, ctx: Context) -> StepState:
        project = self._find(ctx)
        if not project:
            return StepState.absent("already absent")
        if not is_ours(ctx, "projects", project):
            return spared(f"project {project['id']}", "previsions project")
        # `DELETE /projects/{id}` does not remove the project's assignments (measured in the database: 3 orphan
        # `role_assignment` rows after a deletion, including the Project Owner set by the API).
        # We remove them first — the enumeration answers as soon as the client/group principals are gone.
        retirees = 0
        response = ctx.api_seed.query_text(
            "GET",
            "/assignments",
            "roleprincipalassignment",
            params={"resource_type": "project", "resource_id": project["id"]},
        )
        if response.status_code == 200:
            for a in response.json():
                retirees += delete_assignment(ctx, a["assignment"]["id"])
        code = ctx.api_user.delete(f"/projects/{project['id']}")
        forget(ctx, "projects", project)
        return StepState.ok(
            f"{retirees} assignment(s) removed; DELETE /projects/{project['id']} → {code}"
        )


# ── 5. data-team group + role on the project ───────────────────────────────────────────────────────
class GroupStep(Step):
    item_name = "group data-team + Project Contributor role"

    def _find(self, ctx: Context) -> dict | None:
        return ctx.api_user.find("/groups", "group", name=GROUP_NAME)

    def verify(self, ctx: Context) -> StepState:
        group_obj = self._find(ctx)
        if not group_obj:
            return StepState.absent("data-team group missing")
        ctx.ids["group"] = group_obj["id"]
        if "project" not in ctx.ids:
            return StepState.absent("project unknown: assignment cannot be checked")
        grants = permissions(ctx, "project", ctx.ids["project"], "group", group_obj["id"])
        if not grants:
            return StepState.absent("group present, no permission on previsions")
        return StepState.ok(f"{group_obj['id']}, permissions on previsions: {grants}")

    def apply(self, ctx: Context) -> StepState:
        group_obj = self._find(ctx)
        if not group_obj:
            # Creating and deleting a group requires /group/create and /group/delete (2026-10-03, debt 18:
            # before, no permission was checked). Only Tenant Administrator carries them: admin-demo,
            # not claire (Tenant Privileged, 403 measured on stack A).
            group_obj = record_note(
                ctx,
                "groups",
                ctx.api_admin_user.post(
                    "/groups",
                    "group",
                    {
                        "name": GROUP_NAME,
                        "description": f"Data team of the utility (demo) — {MARKER}",
                    },
                ),
            )
        ctx.ids["group"] = group_obj["id"]
        assigned = assign(
            ctx, ROLE_PROJECT_CONTRIBUTOR, "group", group_obj["id"], "project", ctx.ids["project"]
        )
        return StepState.ok(
            f"{group_obj['id']}, Project Contributor on previsions ({'set' if assigned else 'already there'})"
        )

    def delete(self, ctx: Context) -> StepState:
        group_obj = self._find(ctx)
        if not group_obj:
            return StepState.absent("already absent")
        if not is_ours(ctx, "groups", group_obj):
            return spared(f"group {group_obj['id']}", "group data-team")
        note = ""
        if "project" in ctx.ids:
            n, note = unassign(ctx, group_obj["id"], "project", ctx.ids["project"])
            note = f"; {n} assignment(s) deleted {note}".rstrip()
        code = ctx.api_admin_user.delete(f"/groups/{group_obj['id']}")
        forget(ctx, "groups", group_obj)
        return StepState.ok(f"DELETE /groups/{group_obj['id']} → {code}{note}")


# ── 6. application agent-mcp ──────────────────────────────────────────────────────────────────────
class ApplicationStep(Step):
    item_name = "application agent-mcp (secret → dev/.env), limited to previsions + Audit Reader"
    PERMISSION_AUDIT = "/audit/read"

    ENV_KEYS = (
        "GRAAL_MCP_CLIENT_ID",
        "GRAAL_MCP_CLIENT_SECRET",
        "GRAAL_MCP_REALM",
        "GRAAL_MCP_TENANT",
    )

    def _find(self, ctx: Context) -> dict | None:
        return ctx.api_user.find("/applications", "application", name=APPLICATION_NAME)

    def _env_carries(self, ctx: Context, application: dict) -> bool:
        """dev/.env already carries the identifier AND a secret for this application (or --without-env)."""
        if ctx.options.without_env:
            return True
        return env_get("GRAAL_MCP_CLIENT_ID", ctx.cfg.env_file) == application["id"] and bool(
            env_get("GRAAL_MCP_CLIENT_SECRET", ctx.cfg.env_file)
        )

    def _write_env(self, ctx: Context, application: dict) -> bool:
        """The secret is written ONLY to dev/.env (gitignored). Returns True if something changed.

        SEC-10 (2026-10-06): the API now returns `remote_application_secret` only at CREATION; an
        application read back carries none. A dev/.env that already carries it stays as is."""
        if ctx.options.without_env:
            return False
        secret = application.get("remote_application_secret") or ""
        if not secret:
            if self._env_carries(ctx, application):
                return False
            raise StepFailure(
                "the API did not return remote_application_secret: nothing to write to dev/.env"
            )
        wanted = {
            "GRAAL_MCP_CLIENT_ID": application["id"],
            "GRAAL_MCP_CLIENT_SECRET": secret,
            "GRAAL_MCP_REALM": ctx.ids.get("realm", ""),
            "GRAAL_MCP_TENANT": ctx.cfg.tenant,
        }
        change = False
        for key_name, value in wanted.items():
            if env_get(key_name, ctx.cfg.env_file) != value:
                env_guard(ctx)
                env_set(key_name, value, ctx.cfg.env_file)
                change = True
        return change

    def verify(self, ctx: Context) -> StepState:
        application = self._find(ctx)
        if not application:
            return StepState.absent("agent-mcp application missing")
        ctx.ids["application"] = application["id"]
        if not ctx.options.without_env and env_get("GRAAL_MCP_CLIENT_ID", ctx.cfg.env_file) != application["id"]:
            return StepState.absent("application present but dev/.env does not carry its identifier")
        grants = (
            permissions(ctx, "project", ctx.ids["project"], "client", application["id"])
            if "project" in ctx.ids
            else []
        )
        if not grants:
            return StepState.absent("application present, no permission on previsions")
        # `list_audit_actions` (MCP) reads `GET /audit/actions`, guarded by `/audit/read` on the tenant
        # (`AuditActionManager`): without Audit Reader, the tool returns 403 although the site announces
        # "human and agent audit". Set HERE, declaratively, never by hand in the console.
        if not _permission_covered(
            permissions(ctx, "tenant", ctx.cfg.tenant, "client", application["id"]),
            self.PERMISSION_AUDIT,
        ):
            return StepState.absent(f"application without {self.PERMISSION_AUDIT} on the tenant")
        return StepState.ok(
            f"{application['id']} (Keycloak client = this id), secret in dev/.env, permissions {grants}"
            f" + {self.PERMISSION_AUDIT}"
        )

    def apply(self, ctx: Context) -> StepState:
        application = self._find(ctx)
        created = False
        # SEC-10 (2026-10-06): the secret can no longer be read back. An application of ours whose secret dev/.env
        # does not carry is deleted then re-created (creation returns it, once); someone else's is spared.
        if (
            application
            and not application.get("remote_application_secret")
            and not self._env_carries(ctx, application)
        ):
            if not is_ours(ctx, "applications", application):
                raise StepFailure(
                    f"application {application['id']} without a readable secret (SEC-10) and not created by the "
                    "seed: delete it by hand so that the seed recreates it"
                )
            self.delete(ctx)
            application = None
        if not application:
            application = ctx.api_user.post(
                "/applications",
                "application",
                {
                    "name": APPLICATION_NAME,
                    "description": (
                        f"Service account of the MCP agent, limited to the previsions project — {MARKER}"
                    ),
                },
            )
            created = True
            record_note(ctx, "applications", application)
        ctx.ids["application"] = application["id"]
        change = self._write_env(ctx, application)
        # Contributor, not Owner: "without a deletion tool" (scenario §1). `client` principal,
        # identifier = the Keycloak clientId = the application id (AbstractRbacService, S3).
        assign(
            ctx, ROLE_PROJECT_CONTRIBUTOR, "client", application["id"], "project", ctx.ids["project"]
        )
        # Read-only, on the tenant: that is the scope where `/audit/read` is evaluated.
        assign_if_permission_missing(
            ctx,
            ROLE_AUDIT_READER,
            "client",
            application["id"],
            "tenant",
            ctx.cfg.tenant,
            self.PERMISSION_AUDIT,
        )
        return StepState.ok(
            f"{'created' if created else 'already there'}: {application['id']}; dev/.env "
            f"{'updated' if change else 'unchanged'}; Project Contributor on previsions"
            f"; Audit Reader on {ctx.cfg.tenant}"
        )

    def delete(self, ctx: Context) -> StepState:
        application = self._find(ctx)
        if not ctx.options.without_env and any(env_get(key_name, ctx.cfg.env_file) for key_name in self.ENV_KEYS):
            env_guard(ctx)
        retirees = [] if ctx.options.without_env else [key_name for key_name in self.ENV_KEYS if env_unset(key_name, ctx.cfg.env_file)]
        if not application:
            return StepState.absent(f"already absent; keys removed from dev/.env: {retirees}")
        if not is_ours(ctx, "applications", application):
            return spared(f"application {application['id']}", "application agent-mcp")
        note = ""
        if "project" in ctx.ids:
            n, note = unassign(ctx, application["id"], "project", ctx.ids["project"])
            note = f"; {n} assignment(s) deleted {note}".rstrip()
        n, note_t = unassign(ctx, application["id"], "tenant", ctx.cfg.tenant)
        note += f"; {n} on the tenant {note_t}".rstrip()
        code = ctx.api_user.delete(f"/applications/{application['id']}")
        forget(ctx, "applications", application)
        return StepState.ok(
            f"DELETE /applications/{application['id']} → {code}{note}; keys removed from dev/.env: {retirees}"
        )


# ── 7. bucket declaration ─────────────────────────────────────────────────────────────────────────
class BucketStep(Step):
    """Declare a bucket in the graal catalog.

    ⚠️ With the PLATFORM token, not with `claire`'s. Declaring a bucket requires
    `/bucket/edit` **on that bucket** — a permission that cannot exist before it. Measured on
    2026-09-26: `POST /buckets` as claire returns
    `UNAUTHORIZED (400 until backend debt 13, 403 since 2026-10-02) … /bucket/edit on bucket <name>`, whatever her project roles.
    It is a tenant administration gesture, not a contributor gesture; having a project user
    carry it was a mistake of this seed, not a defect of the platform.
    (Still open on the product side: should there be a CREATE permission at tenant level? It is
    written in docs/handoff/J3.md.)
    """

    item_name = "bucket energie-demo declared (uri s3) + Bucket Reader for agent-mcp"
    PERMISSION_READ = "/bucket/read"

    def _find(self, ctx: Context) -> dict | None:
        return ctx.api_admin_user.find("/buckets", "bucket", name=ctx.cfg.bucket)

    def _application(self, ctx: Context) -> dict | None:
        """Looked up by NAME, independently of `ctx.ids`: on `--reset` (reverse order of the steps)
        as on `--steps bucket` alone, the "application" step has not necessarily already run in
        THIS execution while the application itself does exist on the API side."""
        return ctx.api_user.find("/applications", "application", name=APPLICATION_NAME)

    @staticmethod
    def _principal_agent(application: dict) -> tuple[str, str] | None:
        """(principal_type, id) actually verified by RBAC for a call of this application.

        R2.1 (review of 2026-09-28): `("client", application["id"])`. A graal Application
        NO LONGER inherits the permissions of its creator: `TenantBasedReactiveAuthenticationManagerResolver`
        ignores the `user` claim (which Keycloak clients created before R2.1 still carry)
        and classifies the token as CLIENT, verified under its `azp` = the application id. Before R2.1,
        it was `("user", application["user_id"])` — the agent had everything claire had."""
        return ("client", application["id"])

    def verify(self, ctx: Context) -> StepState:
        bucket = self._find(ctx)
        if not bucket:
            # `POST /buckets` goes through the tenant's secret store (S3 keys of the bucket): without
            # `vault-endpoint` in its metadata, the API returns 501 tenant-secret-store (log:
            # "vault-endpoint / vault-token missing from the metadata"). That is workstream 11, not a gap.
            tenant_name = ctx.api_admin.get(f"/tenants/{ctx.cfg.tenant}", "tenant")
            if not (tenant_name.get("metadata") or {}).get("vault-endpoint"):
                return StepState.blocked(
                    "11", f"bucket {ctx.cfg.bucket} not declared; tenant without a secret store"
                )
            return StepState.absent(f"bucket {ctx.cfg.bucket} missing from GET /buckets")
        ctx.ids["bucket"] = bucket["id"]
        detail = f"{bucket['id']} → {bucket.get('uri', {}).get('path', '?')}"
        # Debt 22 (backend/CLAUDE.md): `/bucket/read` is evaluated BEFORE the existence of the resource,
        # so the MCP's `list_bucket_files` returns UNAUTHORIZED (400 until backend debt 13, 403 since 2026-10-02) as long as the `agent-mcp` application
        # (`client` principal, R2.1) does not have the `Bucket Reader` role on THIS specific bucket.
        application = self._application(ctx)
        if not application:
            return StepState.absent(
                f"{detail}; agent-mcp application missing: Bucket Reader cannot be checked"
            )
        principal = self._principal_agent(application)
        grants = permissions(ctx, "bucket", bucket["id"], *principal)
        # `_permission_covered`, NOT "the list is non-empty": a non-empty list that does not cover
        # `/bucket/read` IS absent.
        if not _permission_covered(grants, self.PERMISSION_READ):
            return StepState.absent(
                f"{detail}; agent-mcp ({principal[0]} {principal[1]}) without {self.PERMISSION_READ} "
                f"on this bucket (current permissions: {grants})"
            )
        current_endpoint = (bucket.get("uri") or {}).get("endpoint")
        if current_endpoint != ctx.cfg.s3_internal_endpoint:
            # See `apply`: a bucket created before the `host.k3d.internal` fix
            # (`dev/CLAUDE.md`, "never seaweedfs" trap) keeps `endpoint: http://seaweedfs:8333`
            # in the database — `GET /buckets/{id}/data` then ends in an anonymous 400 (UnknownHostException),
            # RBAC or not.
            return StepState.absent(
                f"{detail}; agent-mcp: {grants} on this bucket; BUT stale endpoint "
                f"({current_endpoint!r} ≠ {ctx.cfg.s3_internal_endpoint!r})"
            )
        return StepState.ok(f"{detail}; agent-mcp: {grants} on this bucket")

    def apply(self, ctx: Context) -> StepState:
        bucket = self._find(ctx)
        created = False
        if not bucket:
            bucket = ctx.api_admin_user.post(
                "/buckets",
                "bucket",
                {
                    "name": ctx.cfg.bucket,
                    "description": (
                        f"ODRÉ data of the demo (pre-aggregated raw/, curated/ filled by the pipeline) — {MARKER}"
                    ),
                    "labels": LABELS,
                    "uri": {
                        "type": "s3",
                        "path": f"s3://{ctx.cfg.bucket}",
                        "endpoint": ctx.cfg.s3_internal_endpoint,
                        "region": "us-east-1",
                        "access_key": ctx.cfg.s3_access_key,
                        "secret_key": ctx.cfg.s3_secret_key,
                    },
                },
            )
            created = True
            record_note(ctx, "buckets", bucket)
        ctx.ids["bucket"] = bucket["id"]
        # Self-repair: a bucket created BEFORE the "host.k3d.internal, never seaweedfs" fix
        # (`dev/CLAUDE.md`, trap of the same name) keeps in the database an `endpoint` that graal-api, for its
        # part, no longer resolves (measured on 2026-09-28 on this very bucket: `http://seaweedfs:8333` instead of
        # `http://host.k3d.internal:8333`). Consequence: `GET /buckets/{id}/data` ends in an anonymous
        # 400 (`UnknownHostException: <bucket>.<host>` — the S3 SDK prefixes the host name with the bucket
        # name, virtual-hosted-style), for WHOEVER reads this bucket, RBAC or not.
        note_endpoint = ""
        current_endpoint = (bucket.get("uri") or {}).get("endpoint")
        if not created and current_endpoint != ctx.cfg.s3_internal_endpoint:
            bucket = ctx.api_admin_user.patch(
                f"/buckets/{bucket['id']}",
                "bucket",
                [{"op": "replace", "path": "/uri/endpoint", "value": ctx.cfg.s3_internal_endpoint}],
            )
            note_endpoint = (
                f"; endpoint repaired ({current_endpoint!r} → {ctx.cfg.s3_internal_endpoint!r})"
            )
        # Measurement: the console browses a bucket with GET /buckets/{id}/data?path= — we say whether it answers.
        code, body = ctx.api_admin_user.status(
            "GET", f"/buckets/{bucket['id']}/data?path=raw/", "file"
        )
        n = len(body) if isinstance(body, list) else "?"
        note_role = "; agent-mcp application missing: Bucket Reader not set"
        application = self._application(ctx)
        principal = self._principal_agent(application) if application else None
        if principal:
            # Without this role on the APPLICATION itself (R2.1: it no longer inherits from claire, see
            # `_principal_agent`), `GET /buckets/{id}/data` returns 400 `/bucket/read on bucket <id>`
            # UNAUTHORIZED for the MCP agent. `assign_if_permission_missing`: only sets Bucket
            # Reader if `/bucket/read` is not already covered.
            assigned = assign_if_permission_missing(
                ctx, ROLE_BUCKET_READER, *principal, "bucket", bucket["id"], self.PERMISSION_READ
            )
            note_role = (
                f"; Bucket Reader for agent-mcp ({principal[0]} {principal[1]}) "
                f"{'set' if assigned else 'already there'} on this bucket"
            )
        return StepState.ok(
            f"{'created' if created else 'already there'}: {bucket['id']}{note_endpoint}; "
            f"GET …/data?path=raw/ → {code} ({n} entries)"
            f"{note_role}"
        )

    def delete(self, ctx: Context) -> StepState:
        bucket = self._find(ctx)
        if not bucket:
            return StepState.absent("already absent")
        if not is_ours(ctx, "buckets", bucket):
            return spared(f"bucket {bucket['id']}", "bucket declared")
        note = ""
        application = self._application(ctx)
        principal = self._principal_agent(application) if application else None
        if principal:
            n, note_desaffect = unassign(ctx, principal[1], "bucket", bucket["id"])
            note = f"; {n} agent-mcp assignment(s) removed {note_desaffect}".rstrip()
        code = ctx.api_admin_user.delete(f"/buckets/{bucket['id']}")
        forget(ctx, "buckets", bucket)
        return StepState.ok(f"DELETE /buckets/{bucket['id']} → {code}{note}")


# ── 8. catalogue ──────────────────────────────────────────────────────────────────────────────────
class CatalogStep(Step):
    item_name = "catalog: raw layer, energie_demo database, tables, fields; Catalog Reader for agent-mcp"
    PERMISSION_CATALOGUE = "/catalog/read"

    def _agent_reader(self, ctx: Context) -> tuple[tuple[str, str] | None, bool]:
        """(the agent's principal, does it have `/catalog/read` on the tenant?)."""
        principal = principal_agent(ctx)
        if not principal:
            return None, False
        grants = permissions(ctx, "tenant", ctx.cfg.tenant, *principal)
        return principal, _permission_covered(grants, self.PERMISSION_CATALOGUE)

    TABLES = {
        "eco2mix": ("Regional éCO2mix, daily average", "raw/eco2mix/", d.SCHEMA_ECO2MIX_DAY),
        "temperature": (
            "Daily regional temperature",
            "raw/temperature/",
            d.SCHEMA_TEMPERATURE,
        ),
    }

    @staticmethod
    def _base(ctx: Context) -> str:
        return f"/layers/{LAYER_NAME}/databases/{DATABASE_NAME}"

    def _description(self, ctx: Context, table: str, title: str) -> str:
        coverage = ctx.ids.get("coverage", {}).get(table)
        measurement = (
            f"MEASURED coverage {coverage[0]} → {coverage[1]}"
            if coverage
            else "coverage: not measured"
        )
        # Trap 6: we cite the observed coverage, never the portal description.
        return f"{title} — source ODRÉ (Licence Ouverte v2.0), 4 regions; {measurement}"

    def verify(self, ctx: Context) -> StepState:
        api = ctx.api_user
        code, _ = api.status("GET", f"/layers/{LAYER_NAME}", "layer")
        if code != 200:
            return StepState.absent(f"GET /layers/{LAYER_NAME} → {code}")
        code, _ = api.status("GET", self._base(ctx), "database")
        if code != 200:
            return StepState.absent(f"GET {self._base(ctx)} → {code}")
        missing_item = []
        fields = 0
        for table, (_, _, schema) in self.TABLES.items():
            code, _ = api.status("GET", f"{self._base(ctx)}/tables/{table}", "table")
            if code != 200:
                missing_item.append(table)
                continue
            presents = {
                f["technical_name"]
                for f in api.entries(f"{self._base(ctx)}/tables/{table}/fields", "field")
            }
            expected_items = {item_name for item_name, *_ in schema}
            if expected_items - presents:
                missing_item.append(f"{table}:{sorted(expected_items - presents)}")
            fields += len(presents & expected_items)
        if missing_item:
            return StepState.absent(f"missing tables/fields: {missing_item}")
        principal, lit = self._agent_reader(ctx)
        if principal and not lit:
            return StepState.absent(
                f"agent-mcp ({principal[1]}) without {self.PERMISSION_CATALOGUE}: list_catalog would return an empty catalog"
            )
        note = "; agent-mcp reads the catalog" if principal else "; agent-mcp application missing"
        return StepState.ok(f"raw/{DATABASE_NAME} : {len(self.TABLES)} tables, {fields} fields{note}")

    def apply(self, ctx: Context) -> StepState:
        api = ctx.api_user
        created_items: list[str] = []
        code, _ = api.status("GET", f"/layers/{LAYER_NAME}", "layer")
        if code != 200:
            api.post(
                "/layers",
                "layer",
                {
                    "technical_name": LAYER_NAME,
                    "name": "Raw",
                    "description": "Raw data uploaded by the producers",
                },
            )
            created_items.append("layer raw")
        code, _ = api.status("GET", self._base(ctx), "database")
        if code != 200:
            api.post(
                f"/layers/{LAYER_NAME}/databases",
                "database",
                {
                    "technical_name": DATABASE_NAME,
                    "name": "energie-demo",
                    "description": "ODRÉ datasets of the utility (demo)",
                },
            )
            created_items.append(f"base {DATABASE_NAME}")
        for table, (title, prefix_value, schema) in self.TABLES.items():
            code, _ = api.status("GET", f"{self._base(ctx)}/tables/{table}", "table")
            if code != 200:
                api.post(
                    f"{self._base(ctx)}/tables",
                    "table",
                    {
                        "technical_name": table,
                        "name": table,
                        "type": "file",
                        "format": "parquet",
                        "uri": f"s3://{ctx.cfg.bucket}/{prefix_value}",
                        "description": self._description(ctx, table, title),
                    },
                )
                created_items.append(f"table {table}")
            presents = {
                f["technical_name"]
                for f in api.entries(f"{self._base(ctx)}/tables/{table}/fields", "field")
            }
            for item_name, type_, nullable, description in schema:
                if item_name in presents:
                    continue
                api.post(
                    f"{self._base(ctx)}/tables/{table}/fields",
                    "field",
                    {
                        "technical_name": item_name,
                        "name": item_name,
                        "type": type_,
                        "nullable": nullable,
                        "description": description,
                    },
                )
                created_items.append(f"{table}.{item_name}")
        # Read-only, on the demo tenant: the scope where `/catalog/read` of a layer is
        # evaluated for a principal without a role of its own on the layer (debt 55).
        principal = principal_agent(ctx)
        note = "; agent-mcp application missing: Catalog Reader not set"
        if principal:
            assigned = assign_if_permission_missing(
                ctx, ROLE_CATALOG_READER, *principal, "tenant", ctx.cfg.tenant, self.PERMISSION_CATALOGUE
            )
            note = f"; Catalog Reader for agent-mcp {'set' if assigned else 'already there'} on {ctx.cfg.tenant}"
        return StepState.ok(
            f"{len(created_items)} object(s) created"
            + (f": {created_items[:4]}…" if len(created_items) > 4 else f": {created_items}")
            + note
        )

    def delete(self, ctx: Context) -> StepState:
        api = ctx.api_user
        deleted = []
        code, _ = api.status("GET", self._base(ctx), "database")
        if code == 200:
            for table in self.TABLES:
                code_t, _ = api.status("GET", f"{self._base(ctx)}/tables/{table}", "table")
                if code_t != 200:
                    continue
                for entry in api.entries(f"{self._base(ctx)}/tables/{table}/fields", "field"):
                    api.delete(f"{self._base(ctx)}/tables/{table}/fields/{entry['technical_name']}")
                api.delete(f"{self._base(ctx)}/tables/{table}")
                deleted.append(table)
            api.delete(self._base(ctx))
            deleted.append(DATABASE_NAME)
        code, _ = api.status("GET", f"/layers/{LAYER_NAME}", "layer")
        if code == 200 and not api.entries(f"/layers/{LAYER_NAME}/databases", "database"):
            api.delete(f"/layers/{LAYER_NAME}")
            deleted.append(LAYER_NAME)
        principal = principal_agent(ctx)
        if principal:
            # That role only: Audit Reader, on the same tenant, belongs to the application step.
            n, note = unassign(ctx, principal[1], "tenant", ctx.cfg.tenant, role=ROLE_CATALOG_READER)
            if n:
                deleted.append(f"Catalog Reader of agent-mcp ({n}) {note}".rstrip())
        return StepState.ok(f"deleted: {deleted}") if deleted else StepState.absent("already absent")


# ── 9. DAG pre-built at 80% ───────────────────────────────────────────────────────────────────────
# Column types of the low-code engine (`SparkTypes`: int32, int64, str, bool, double — no date,
# nor decimal). A Parquet date is declared as `str`: the structure only serves the propagated schema.
_ENGINE_TYPE = {"string": "str", "date32[day]": "str", "double": "double", "int64": "int64"}


def engine_structure(schema: list[tuple[str, str, bool, str]]) -> str:
    """`code_insee_region:str, …` — the `structure` parameter of an S3 read of the editor.

    Without it, "Export" refuses the demo DAG ("an upstream read has no structure",
    measured on dev on 2026-10-06): the join and the filter need the schema of their sources."""
    return ", ".join(f"{item_name}:{_ENGINE_TYPE[type_]}" for item_name, type_, _nullable, _doc in schema)


def flow_demo(bucket: str) -> dict:
    """The graph as the console stores it (`metadata.flow`, `web/apps/console/src/features/editor`):
    two S3 reads, a join and a filter. The aggregation and the Parquet write to
    `curated/` are MISSING: that is what act 3 adds in front of the audience."""
    return {
        "nodes": [
            {
                "id": "readS3",
                "type": "readS3",
                "kind": "source",
                "label": "éCO2mix (raw)",
                "position": {"x": 40, "y": 40},
                "params": {
                    "path": f"s3://{bucket}/raw/eco2mix/",
                    "format": "parquet",
                    "structure": engine_structure(d.SCHEMA_ECO2MIX_DAY),
                },
            },
            {
                "id": "readS3-2",
                "type": "readS3",
                "kind": "source",
                "label": "Temperatures (raw)",
                "position": {"x": 40, "y": 240},
                "params": {
                    "path": f"s3://{bucket}/raw/temperature/",
                    "format": "parquet",
                    "structure": engine_structure(d.SCHEMA_TEMPERATURE),
                },
            },
            {
                "id": "join",
                "type": "join",
                "kind": "transform",
                "label": "Region × day join",
                "position": {"x": 360, "y": 140},
                "params": {"on": "code_insee_region, date", "how": "inner"},
            },
            {
                "id": "filter",
                "type": "filter",
                "kind": "transform",
                "label": "Full days",
                "position": {"x": 680, "y": 140},
                "params": {"condition": "nb_mesures >= 46 and tmoy is not null"},
            },
        ],
        "edges": [
            {"id": "e-eco-join", "source": "readS3", "target": "join"},
            {"id": "e-temp-join", "source": "readS3-2", "target": "join"},
            {"id": "e-join-filter", "source": "join", "target": "filter"},
        ],
    }


def _read_without_structure(node: dict) -> bool:
    return node.get("type") == "readS3" and not node.get("params", {}).get("structure")


class GraphStep(Step):
    item_name = "DAG previsions-conso-temperature (80%: reads, join, filter)"

    def _find(self, ctx: Context) -> dict | None:
        return ctx.api_user.find("/graphs", "graph", {"size": 200}, name=GRAPH_NAME)

    def verify(self, ctx: Context) -> StepState:
        graph = self._find(ctx)
        if not graph:
            return StepState.absent("graph missing from GET /graphs")
        ctx.ids["graph"] = graph["id"]
        entries = graph.get("metadata", {}).get("flow", {}).get("nodes", [])
        if len(entries) != 4:
            return StepState.absent(f"{len(entries)} nodes instead of 4")
        without = [n["id"] for n in entries if _read_without_structure(n)]
        if without:
            return StepState.absent(f"read(s) without `structure`: {without} — the export of act 3 would be refused")
        return StepState.ok(f"{graph['id']}, {len(entries)} nodes, typed reads")

    def apply(self, ctx: Context) -> StepState:
        graph = self._find(ctx)
        if graph:
            ctx.ids["graph"] = graph["id"]
            nodes = graph.get("metadata", {}).get("flow", {}).get("nodes", [])
            if len(nodes) == 4 and any(_read_without_structure(n) for n in nodes):
                # Graph seeded before the `structure`: we set it, without touching the rest (JSON Patch).
                wanted_items = {n["id"]: n for n in flow_demo(ctx.cfg.bucket)["nodes"]}
                for n in nodes:
                    if _read_without_structure(n) and n["id"] in wanted_items:
                        n["params"]["structure"] = wanted_items[n["id"]]["params"]["structure"]
                ctx.api_user.patch(
                    f"/graphs/{graph['id']}",
                    "graph",
                    [{"op": "replace", "path": "/metadata/flow/nodes", "value": nodes}],
                )
                return StepState.ok(f"repaired: {graph['id']} (`structure` set on the reads)")
            return StepState.ok(f"already there: {graph['id']}")
        graph = ctx.api_user.post(
            "/graphs",
            "graph",
            {
                "name": GRAPH_NAME,
                "description": (
                    "Regional consumption × temperature — join and filter in place, "
                    f"aggregation and write still to do — {MARKER}"
                ),
                "type": "lowcode",
                "version": "0.1",
                "labels": LABELS,
                "metadata": {
                    "flow": flow_demo(ctx.cfg.bucket),
                    "compatible_framework": {"pyspark": True, "pandas": True},
                },
            },
        )
        record_note(ctx, "graphs", graph)
        ctx.ids["graph"] = graph["id"]
        return StepState.ok(f"created: {graph['id']} (4 nodes, 3 edges)")

    def delete(self, ctx: Context) -> StepState:
        graph = self._find(ctx)
        if not graph:
            return StepState.absent("already absent")
        if not is_ours(ctx, "graphs", graph):
            return spared(f"graph {graph['id']}", "Demo DAG")
        code = ctx.api_user.delete(f"/graphs/{graph['id']}")
        forget(ctx, "graphs", graph)
        return StepState.ok(f"DELETE /graphs/{graph['id']} → {code}")


# ── 10. job python ────────────────────────────────────────────────────────────────────────────────
class JobStep(Step):
    item_name = (
        "job job_conso_temp (python, code = jobs/job_conso_temp.py, S3 credentials through the vault)"
    )
    # Read by the MCP server (`web/apps/mcp/src/config.ts`): the identity of `create_job`.
    IDENTITY_ENV_KEY = "GRAAL_MCP_IDENTITY_ID"

    # Debt 28 (backend/CLAUDE.md): these two keys must no longer end up in `options.env`
    # (and therefore in a `graal-run` ConfigMap), but in `job.secrets` — the tenant's vault
    # (ADR 0015, sealed with AES-256-GCM in the database). The job reads them from the file dropped by
    # the `pull-secrets-and-files` init container (see `dev/seed/jobs/job_conso_temp.py`).
    SECRET_NAMES = ("AWS_ACCESS_KEY_ID", "AWS_SECRET_ACCESS_KEY")
    PERMISSION_READ_SECRET = "/secret/read"
    PERMISSION_READ_JOB = "/job/read"

    def _find(self, ctx: Context) -> dict | None:
        return ctx.api_user.find(
            f"/projects/{ctx.ids['project']}/jobs", "job", {"size": 200}, name=JOB_NAME
        )

    @staticmethod
    def _identity(ctx: Context, create: bool) -> dict | None:
        """The identity (Keycloak client of the realm) under which the job runs: `job.identity_id`.

        Measured on 2026-09-25: without `identity_id`, `POST /projects/{id}/jobs` returns 500
        (`Value for parameter identity_id must not be null` — the R2DBC adapter does no bindNull);
        with an identity created by `POST /identities`, 201. The scheduler resolves it at every run."""
        identity = ctx.api_user.find("/identities", "identity", name=IDENTITY_NAME)
        if identity or not create:
            return identity
        return ctx.api_user.post(
            "/identities",
            "identity",
            {
                "name": IDENTITY_NAME,
                "description": f"Execution identity of the demo job — {MARKER}",
            },
        )

    @staticmethod
    def _secret_value(ctx: Context, item_name: str) -> str:
        return {
            "AWS_ACCESS_KEY_ID": ctx.cfg.s3_access_key,
            "AWS_SECRET_ACCESS_KEY": ctx.cfg.s3_secret_key,
        }[item_name]

    @classmethod
    def _secret(cls, ctx: Context, item_name: str, create: bool) -> dict | None:
        """The platform secret (`POST /secrets`) that carries ONE S3 key. The vault of the `graal`
        context has been open since 2026-09-26 (`SecretManager`: "What changes" — no more
        501 `tenant-secret-store`), all there was to do was use it."""
        secret = ctx.api_user.find("/secrets", "secret", name=item_name)
        if secret or not create:
            return secret
        return ctx.api_user.post(
            "/secrets",
            "secret",
            {
                "name": item_name,
                "data": cls._secret_value(ctx, item_name),
                "description": (
                    f"S3 credential of the demo job, read by pull-secrets-and-files — {MARKER}"
                ),
                "labels": LABELS,
            },
        )

    @classmethod
    def _secrets_and_permissions(
        cls, ctx: Context, identity: dict | None, create: bool
    ) -> tuple[list[dict], list[str]]:
        """The secrets (created if `create`), and `Secret Reader` set for the job's IDENTITY on
        each — NOT its owner.

        ⚠️ It is NOT the same principal as an Application (`BucketStep._principal_agent`):
        the Keycloak client of an Identity carries ONLY the `tenant` mapper
        (`KeycloakRemoteIdentityRegistryAdapter.mapToClientRepresentation`, no `user` mapper).
        Its token therefore remains `AuthenticationType.CLIENT` (`TenantBasedReactiveAuthenticationManagerResolver`),
        and RBAC verifies ITS OWN id (`principal_type=client, principal_id=identity['id']`) —
        it is the identity that calls `GET /jobs/{id}/runs/{id}/files/unseal.properties` at pod
        startup (`pull-secrets-and-files.yaml.ftl`), not claire. `assign_if_permission_missing`,
        not `assign`: a new identity normally has NO permission elsewhere, but nothing
        prevents an unrelated permission from already lying on this precise resource."""
        notes = []
        secrets = []
        for item_name in cls.SECRET_NAMES:
            secret = cls._secret(ctx, item_name, create)
            if not secret:
                notes.append(f"secret {item_name} missing")
                continue
            if create:
                record_note(ctx, "secrets", secret)
            secrets.append(secret)
            if identity:
                assigned = assign_if_permission_missing(
                    ctx,
                    ROLE_SECRET_READER,
                    "client",
                    identity["id"],
                    "secret",
                    secret["id"],
                    cls.PERMISSION_READ_SECRET,
                )
                notes.append(
                    f"Secret Reader ({item_name}) {'set' if assigned else 'already there'} for the identity"
                )
        return secrets, notes

    def verify(self, ctx: Context) -> StepState:
        if "project" not in ctx.ids:
            return StepState.absent("project missing")
        job = self._find(ctx)
        if not job:
            return StepState.absent("job missing from GET /projects/{id}/jobs")
        ctx.ids["job"] = job["id"]
        libs = len(job.get("libraries") or [])
        identity = self._identity(ctx, create=False)
        secrets, _ = self._secrets_and_permissions(ctx, identity, create=False)
        if len(secrets) < len(self.SECRET_NAMES):
            missing = set(self.SECRET_NAMES) - {s["name"] for s in secrets}
            return StepState.absent(
                f"{job['id']}: missing secret(s) (debt 28): {sorted(missing)}"
            )
        expected_ids = {s["id"] for s in secrets}
        ids_job = set(job.get("secrets") or [])
        if not expected_ids <= ids_job:
            return StepState.absent(
                f"{job['id']}: job.secrets ({sorted(ids_job)}) does not reference the "
                f"{len(expected_ids)} expected secret(s) (debt 28)"
            )
        identity_env = "" if ctx.options.without_env else env_get(self.IDENTITY_ENV_KEY, ctx.cfg.env_file)
        if identity and not ctx.options.without_env and identity_env != identity["id"]:
            return StepState.absent(
                f"{job['id']}: dev/.env does not carry {self.IDENTITY_ENV_KEY}={identity['id']} "
                "(the MCP create_job depends on it)"
            )
        env = (job.get("options") or {}).get("env") or {}
        leaks = [c for c in self.SECRET_NAMES if c in env]
        if leaks:
            return StepState.absent(
                f"{job['id']}: {leaks} still in options.env (debt 28 not closed)"
            )
        if identity:
            without_permission = [
                s["name"]
                for s in secrets
                if not _permission_covered(
                    permissions(ctx, "secret", s["id"], "client", identity["id"]),
                    self.PERMISSION_READ_SECRET,
                )
            ]
            if without_permission:
                return StepState.absent(f"{job['id']}: identity without Secret Reader on {without_permission}")
            if not _permission_covered(
                permissions(ctx, "job", job["id"], "client", identity["id"]), self.PERMISSION_READ_JOB
            ):
                return StepState.absent(
                    f"{job['id']}: identity without /job/read on the job (unseal.properties would return 400)"
                )
        return StepState.ok(
            f"{job['id']} (options.type={job.get('options', {}).get('type')}, {libs} library(ies), "
            f"S3 credentials through the vault: {list(self.SECRET_NAMES)})"
        )

    def apply(self, ctx: Context) -> StepState:
        job = self._find(ctx)
        notes = []
        identity = self._identity(ctx, create=True)
        assert identity is not None
        ctx.ids["identity"] = identity["id"]
        # R2.1 (review of 2026-09-29, point 7): the identity of `create_job` for agent-mcp is
        # GIVEN by the MCP server configuration, not discovered through `GET /identities`.
        # Least privilege: no identity read role is granted to the Application (such a
        # role would open the tenant's identities to it, sealed secrets included in the
        # Internal view); a single value, in dev/.env (gitignored), that no RBAC can render empty.
        if not ctx.options.without_env and env_get(self.IDENTITY_ENV_KEY, ctx.cfg.env_file) != identity["id"]:
            env_guard(ctx)
            env_set(self.IDENTITY_ENV_KEY, identity["id"], ctx.cfg.env_file)
            notes.append(f"{self.IDENTITY_ENV_KEY}={identity['id']} written to dev/.env")
        # Security review of 2026-10-02: setting an identity on a job requires `/identity/use` on
        # it. The agent receives this permission on THIS identity only — the one its configuration
        # gives it —, never on the other identities of the tenant.
        # An Application is only listed to its owner (claire): the seed run under
        # another user (admin-demo) did not see it and set nothing (measured on dev on
        # 2026-10-02). Failing that, the configured id of the agent (GRAAL_MCP_CLIENT_ID, written by step 6).
        application = BucketStep()._application(ctx)
        if not application and _env_agent(ctx, "GRAAL_MCP_CLIENT_ID"):
            application = {"id": _env_agent(ctx, "GRAAL_MCP_CLIENT_ID")}
        if application:
            principal = BucketStep._principal_agent(application)
            assigned = assign_if_permission_missing(
                ctx, ROLE_IDENTITY_USER, *principal, "identity", identity["id"], "/identity/use"
            )
            notes.append(f"Identity User for agent-mcp {'set' if assigned else 'already there'} on the job identity")
        secrets, notes_secrets = self._secrets_and_permissions(ctx, identity, create=True)
        notes.extend(notes_secrets)
        if len(secrets) < len(self.SECRET_NAMES):
            return StepState.failure("S3 secret(s) not created (debt 28): " + "; ".join(notes))
        ids_secrets = [s["id"] for s in secrets]
        if not job:
            code_source = (SEED_DIR / "jobs" / JOB_FILE).read_bytes()
            libraries: list[dict] = []
            # The code arrives through a `file` library (POST /libraries → S3 key, copied into /workspace
            # by the scheduler). Measured, not assumed: if the upload fails, the job is created without it, and we say so.
            code_http, body = _post_measurement_file(
                ctx.api_user, "/libraries", "blobmetadata", JOB_FILE, code_source
            )
            if (
                code_http in (200, 201)
                and isinstance(body, list)
                and body
                and body[0].get("key")
            ):
                libraries = [{"type": "file", "key": body[0]["key"]}]
                ctx.ids["library"] = body[0]["key"]
                notes.append(
                    f"POST /libraries → {code_http} (key {body[0]['key']}, md5 {md5_hex(code_source)[:8]})"
                )
            elif code_http == 400 and "TENANT_CONFIGURATION" in str(body):
                # `libraries-blob-storage-*` metadata missing from the tenant: it is the tenant provisioning
                # (workstream 11) that sets them. The job is created without its code, and we say so.
                notes.append(
                    "POST /libraries → 400 TENANT_CONFIGURATION_ERROR: job created WITHOUT library [blocked by 11]"
                )
            else:
                notes.append(
                    f"POST /libraries → {code_http} {str(body)[:120]}: job created WITHOUT library"
                )
            job = ctx.api_user.post(
                f"/projects/{ctx.ids['project']}/jobs",
                "job",
                {
                    "name": JOB_NAME,
                    "description": (
                        f"Reads raw/, joins, aggregates, writes curated/ in Parquet — {MARKER}"
                    ),
                    "identity_id": identity["id"],
                    "labels": LABELS,
                    "timeout_seconds": 900,
                    "max_retries": 0,
                    "libraries": libraries,
                    "secrets": ids_secrets,
                    "options": {
                        "type": "python",
                        "file": JOB_FILE,
                        "instance_type": "Standard_Development_D1_v1",
                        # Debt 28 CLOSED: the S3 credentials are NO LONGER in the job's environment
                        # (hence no longer in a `graal-run` ConfigMap, readable by anyone with
                        # access to the namespace). They arrive through `job.secrets` above, stored in
                        # the database in sealed form (ADR 0015); the `pull-secrets-and-files`
                        # init container calls the API back with the job's IDENTITY and drops
                        # `/workspace/secrets/unseal.properties` (name=data, one line per secret),
                        # which the job code now reads as a fallback (see `jobs/job_conso_temp.py`).
                        "env": {
                            "GRAAL_BUCKET": ctx.cfg.bucket,
                            "GRAAL_S3_ENDPOINT": ctx.cfg.s3_internal_endpoint,
                        },
                    },
                },
            )
            record_note(ctx, "jobs", job)
            notes.insert(
                0, f"created: {job['id']} (secrets through the vault: {list(self.SECRET_NAMES)})"
            )
        else:
            notes.append(f"already there: {job['id']}")
            # Debt 28 self-repair: a job created BEFORE this fix carried both keys in
            # cleartext in `options.env`. We migrate them to `job.secrets` and remove them from
            # `options.env`, in one go — RFC 6902 JSON Patch (rule 5 of `web/CLAUDE.md`,
            # same contract on the seed side).
            patch: list[dict] = []
            ids_job = set(job.get("secrets") or [])
            if not set(ids_secrets) <= ids_job:
                patch.append(
                    {"op": "add", "path": "/secrets", "value": sorted(ids_job | set(ids_secrets))}
                )
            env = dict((job.get("options") or {}).get("env") or {})
            leaks = [c for c in self.SECRET_NAMES if c in env]
            for key_name in leaks:
                patch.append({"op": "remove", "path": f"/options/env/{key_name}"})
            # The CODE of a job already there may date from before the vault read fallback
            # (`jobs/job_conso_temp.py`, debt 28). We first compare the content CURRENTLY
            # referenced (`GET /libraries/{key}` downloads the blob as is) with the local file, and only
            # send it again (`POST /libraries`, a NEW key at every call) if it differs —
            # otherwise each `apply` would leave one more orphan blob in object storage.
            code_source = (SEED_DIR / "jobs" / JOB_FILE).read_bytes()
            current_keys = [b.get("key") for b in (job.get("libraries") or []) if b.get("key")]
            same_code = False
            if current_keys:
                dl_response = ctx.api_user.query_text("GET", f"/libraries/{current_keys[0]}")
                same_code = dl_response.status_code == 200 and dl_response.content == code_source
            if not same_code:
                code_http, body = _post_measurement_file(
                    ctx.api_user, "/libraries", "blobmetadata", JOB_FILE, code_source
                )
                if (
                    code_http in (200, 201)
                    and isinstance(body, list)
                    and body
                    and body[0].get("key")
                ):
                    new_key = body[0]["key"]
                    patch.append(
                        {
                            "op": "add",
                            "path": "/libraries",
                            "value": [{"type": "file", "key": new_key}],
                        }
                    )
                    notes.append(f"code reloaded (debt 28) → library {new_key}")
                else:
                    notes.append(
                        f"POST /libraries (code repair) → {code_http}: code NOT reloaded"
                    )
            if patch:
                job = ctx.api_user.patch(f"/jobs/{job['id']}", "job", patch)
                notes.append(
                    f"PATCH /jobs/{{id}} (debt 28): secrets referenced, {leaks} removed from options.env"
                )
        ctx.ids["job"] = job["id"]
        # The identity reads its secrets THROUGH the job: `GET /jobs/{id}/runs/{id}/files/unseal.properties`
        # requires `/job/read` on THIS job before even looking at the secrets. Without it, measured on
        # 2026-09-28: 400 `[UNAUTHORIZED] … /project/read on project …, /job/read on job …`, the
        # file is never dropped and the job ends with `AWS Error ACCESS_DENIED`.
        assigned = assign_if_permission_missing(
            ctx, ROLE_JOB_READER, "client", identity["id"], "job", job["id"], self.PERMISSION_READ_JOB
        )
        notes.append(f"Job Reader {'set' if assigned else 'already there'} for the identity")
        if ctx.options.measure_run:
            # ⚠️ `infrastructure_id` IS MANDATORY, and this measurement did not pass it.
            #
            # The original comment said "Need at least an infrastructure or a device […] as long
            # as workstream 12 has not fixed the shape of the infrastructure". That workstream arrived:
            # `createRunForJob` now refuses cleanly, and the measurement therefore returned
            #   400 {'code': 'MISSING_PARAMETER', 'message': 'Parameter infrastructure_id is mandatory'}
            # (noted on 2026-09-27) — a failure of the measurement of ACT 4 of the demo, displayed
            # in a green line because the measurement is informative and the DETAIL is truncated at
            # 100 characters. So we pass the infrastructure, and when there is none we SAY so
            # instead of firing a POST whose answer we already know.
            #
            # `InfrastructureStep` runs AFTER this one: at the first run of the seed there is no
            # infrastructure yet, and that is normal. On replay — the demo case — it is there.
            infra = ctx.api_user.find("/infrastructures", "infrastructure", name=INFRA_NAME)
            if not infra:
                notes.append(
                    "POST /jobs/{id}/runs not measured: no infrastructure '"
                    + INFRA_NAME
                    + "' (it is created by the next step — rerun --measure-run afterwards)"
                )
                return StepState.ok(" ; ".join(notes))
            code_http, body = ctx.api_user.status(
                "POST",
                f"/jobs/{job['id']}/runs",
                "jobrun",
                {
                    "name": "seed measurement",
                    "description": "createRunForJob measured by dev/seed",
                    "infrastructure_id": infra["id"],
                },
            )
            notes.append(f"POST /jobs/{{id}}/runs → {code_http} {str(body)[:100]}")
            if code_http in (200, 201) and isinstance(body, dict) and body.get("id"):
                code_del = ctx.api_user.query_text(
                    "DELETE", f"/jobs/{job['id']}/runs/{body['id']}"
                ).status_code
                notes.append(f"run {body['id']} deleted → {code_del}")
        return StepState.ok(" ; ".join(notes))

    def delete(self, ctx: Context) -> StepState:
        job = self._find(ctx) if "project" in ctx.ids else None
        notes = []
        if job and not is_ours(ctx, "jobs", job):
            return spared(f"job {job['id']}", "job job_conso_temp")
        if job:
            notes.append(f"DELETE /jobs/{job['id']} → {ctx.api_user.delete(f'/jobs/{job["id"]}')}")
        identity = self._identity(ctx, create=False)
        for item_name in self.SECRET_NAMES:
            secret = ctx.api_user.find("/secrets", "secret", name=item_name)
            if not secret:
                continue
            if not is_ours(ctx, "secrets", secret):
                notes.append(f"secret {item_name} kept (not created by the seed)")
                continue
            if identity:
                unassign(ctx, identity["id"], "secret", secret["id"])
            code = ctx.api_user.delete(f"/secrets/{secret['id']}")
            forget(ctx, "secrets", secret)
            notes.append(f"DELETE /secrets/{secret['id']} ({item_name}) → {code}")
        if identity and not is_ours(ctx, "identities", identity):
            notes.append(f"identity {identity['id']} kept (not created by the seed)")
            identity = None
        if identity:
            notes.append(
                f"DELETE /identities/{identity['id']} → {ctx.api_user.delete(f'/identities/{identity["id"]}')}"
            )
            if not ctx.options.without_env and env_get(self.IDENTITY_ENV_KEY, ctx.cfg.env_file):
                env_guard(ctx)
            if not ctx.options.without_env and env_unset(self.IDENTITY_ENV_KEY, ctx.cfg.env_file):
                notes.append(f"{self.IDENTITY_ENV_KEY} removed from dev/.env")
        return StepState.ok(" ; ".join(notes)) if notes else StepState.absent("already absent")


def _post_measurement_file(
    api: Api, file_or_url_path: str, type_: str, item_name: str, file_content: bytes
) -> tuple[int, Any]:
    response = api.query_text(
        "POST", file_or_url_path, type_, file_list={"filename": (item_name, file_content, "application/octet-stream")}
    )
    try:
        body = response.json() if response.content else None
    except ValueError:
        body = response.text
    return response.status_code, body


# ── 10 bis. low-code S3: the bucket designated for the project, the job identity allowed ────────────────
class LowCodeS3Step(Step):
    """A low-code run only receives the keys of a bucket if (a) the bucket carries the label
    `graal.systems/project` = the job's project, and (b) the job's IDENTITY has `/bucket/read`, plus
    `/bucket/edit` to write (backend: `LowCodeS3Credentials`, control review of 2026-09-30).
    Without this step, a clean seed makes every low-code S3 run of the demo fail with
    400 `LOWCODE_S3_BUCKET`. Measured on dev on 2026-09-30: with both, run 907d6f04 `complete`,
    read of `raw/eco2mix` and Parquet write.

    The label is set under the demo admin account: it requires `/project/edit` on the targeted project.
    `Bucket Contributor` is checked permission by permission (`_permission_covered`): a
    tenant-wide role would make the identity look already provided."""

    item_name = "low-code S3 (bucket project label, Bucket Contributor of the job identity)"
    PERMISSIONS = ("/bucket/read", "/bucket/edit")

    def _object_list(self, ctx: Context) -> tuple[dict | None, dict | None]:
        bucket = ctx.api_admin_user.find("/buckets", "bucket", name=ctx.cfg.bucket)
        identity = ctx.api_user.find("/identities", "identity", name=IDENTITY_NAME)
        return bucket, identity

    def _gaps(self, ctx: Context, bucket: dict, identity: dict) -> list[str]:
        gaps = []
        if (bucket.get("labels") or {}).get(PROJECT_LABEL) != ctx.ids.get("project"):
            gaps.append(f"label {PROJECT_LABEL}")
        grants = permissions(ctx, "bucket", bucket["id"], "client", identity["id"])
        gaps += [p for p in self.PERMISSIONS if not _permission_covered(grants, p)]
        return gaps

    def verify(self, ctx: Context) -> StepState:
        bucket, identity = self._object_list(ctx)
        if not bucket or not identity or not ctx.ids.get("project"):
            return StepState.absent("bucket, job identity or project missing")
        gaps = self._gaps(ctx, bucket, identity)
        if gaps:
            return StepState.absent("missing: " + ", ".join(gaps))
        return StepState.ok(f"bucket {bucket['id']} → project {ctx.ids['project']}, identity {identity['id']} reads and writes")

    def apply(self, ctx: Context) -> StepState:
        bucket, identity = self._object_list(ctx)
        if not bucket or not identity or not ctx.ids.get("project"):
            return StepState.blocked("bucket / job", "bucket, job identity or project missing")
        notes = []
        labels = bucket.get("labels") or {}
        if labels.get(PROJECT_LABEL) != ctx.ids["project"]:
            file_or_url_path = "/labels/" + PROJECT_LABEL.replace("~", "~0").replace("/", "~1")
            operations = (
                [{"op": "add", "path": file_or_url_path, "value": ctx.ids["project"]}]
                if bucket.get("labels") is not None
                else [{"op": "add", "path": "/labels", "value": {PROJECT_LABEL: ctx.ids["project"]}}]
            )
            ctx.api_admin_user.patch(f"/buckets/{bucket['id']}", "bucket", operations)
            notes.append(f"label {PROJECT_LABEL} set")
        assigned = assign_if_permission_missing(
            ctx, ROLE_BUCKET_CONTRIBUTOR, "client", identity["id"], "bucket", bucket["id"], "/bucket/edit"
        )
        notes.append(f"Bucket Contributor {'set' if assigned else 'already there'}")
        return StepState.ok(" ; ".join(notes))

    def delete(self, ctx: Context) -> StepState:
        bucket, identity = self._object_list(ctx)
        if not bucket:
            return StepState.absent("bucket already absent")
        notes = []
        label = (bucket.get("labels") or {}).get(PROJECT_LABEL)
        if label and label == ctx.ids.get("project"):
            file_or_url_path = "/labels/" + PROJECT_LABEL.replace("~", "~0").replace("/", "~1")
            ctx.api_admin_user.patch(f"/buckets/{bucket['id']}", "bucket", [{"op": "remove", "path": file_or_url_path}])
            notes.append(f"label {PROJECT_LABEL} removed")
        if identity:
            n, note = unassign(ctx, identity["id"], "bucket", bucket["id"])
            notes.append(f"{n} assignment(s) of the identity removed{' — ' + note if note else ''}")
        return StepState.ok(" ; ".join(notes) or "nothing to remove")


# ── 11. MLflow experiment (expendable) ────────────────────────────────────────────────────────────
class ExperimentStep(Step):
    item_name = "experiment previsions-conso + 2 runs (MLflow facade, if it answers)"

    RUNS = (
        (
            "regression-lineaire",
            {"model": "LinearRegression", "features": "tmoy"},
            {"rmse": 412.7, "r2": 0.81},
        ),
        (
            "gradient-boosting",
            {"model": "GradientBoosting", "features": "tmoy,tmin,tmax"},
            {"rmse": 358.2, "r2": 0.86},
        ),
    )

    def _path(self, ctx: Context) -> str:
        return f"/projects/{ctx.ids['project']}/experiments"

    def _find(self, ctx: Context) -> dict | None:
        return ctx.api_user.find(
            self._path(ctx), "experiment", {"size": 200}, name=EXPERIMENT_NAME
        )

    def verify(self, ctx: Context) -> StepState:
        if "project" not in ctx.ids:
            return StepState.absent("project missing")
        code, body = ctx.api_user.status("GET", self._path(ctx), "experiment")
        if code == 501:
            return StepState.blocked("facade", f"GET …/experiments → 501 {str(body)[:80]}")
        experience = self._find(ctx)
        if not experience:
            return StepState.absent("experiment missing")
        ctx.ids["experiment"] = experience["id"]
        runs = ctx.api_user.entries(
            f"{self._path(ctx)}/{experience['id']}/runs", "experimentrun", {"size": 200}
        )
        return (
            StepState.ok(f"{experience['id']}, {len(runs)} run(s)")
            if len(runs) >= 2
            else StepState.absent(f"{len(runs)} run(s) out of 2")
        )

    def apply(self, ctx: Context) -> StepState:
        if "project" not in ctx.ids:
            return StepState.failure("project missing")
        try:
            experience = self._find(ctx)
        except FeatureDisabled as e:
            return StepState.blocked("facade", f"{e.message} — act 6 dropped")
        notes = []
        if not experience:
            experience = ctx.api_user.post(
                self._path(ctx),
                "experiment",
                {
                    "name": EXPERIMENT_NAME,
                    "description": f"Consumption ~ temperature, two models compared — {MARKER}",
                    "labels": LABELS,
                },
            )
            record_note(ctx, "experiments", experience)
            notes.append(f"created: {experience['id']}")
        ctx.ids["experiment"] = experience["id"]
        base = f"{self._path(ctx)}/{experience['id']}/runs"
        existing_items = {
            r.get("name"): r for r in ctx.api_user.entries(base, "experimentrun", {"size": 200})
        }
        for item_name, params, metrics in self.RUNS:
            if item_name in existing_items:
                continue
            run = ctx.api_user.post(
                base,
                "experimentrun",
                {"name": item_name, "description": f"Seeded run: {params['model']}"},
            )
            codes = []
            # No `POST …/params`: measured 500 on 2026-09-25 (the params SQL query requires `step` and
            # `timestamp`, which the route does not have — backend defect). The parameters go in the description.
            for key_name, value in metrics.items():
                codes.append(
                    ctx.api_user.query_text(
                        "POST",
                        f"{base}/{run['id']}/metrics",
                        params={
                            "key": key_name,
                            "value": value,
                            "step": 0,
                            "timestamp": int(time.time() * 1000),
                        },
                    ).status_code
                )
            notes.append(f"run {item_name}: {run['id']} (metrics → {codes})")
        return StepState.ok(" ; ".join(notes) or f"already there: {experience['id']}, {len(existing_items)} runs")

    def delete(self, ctx: Context) -> StepState:
        if "project" not in ctx.ids:
            return StepState.absent("project missing")
        try:
            experience = self._find(ctx)
        except FeatureDisabled:
            return StepState.skip("facade disabled")
        if not experience:
            return StepState.absent("already absent")
        if not is_ours(ctx, "experiments", experience):
            return spared(f"experiment {experience['id']}", "previsions-conso experiment")
        base = f"{self._path(ctx)}/{experience['id']}"
        for run in ctx.api_user.entries(f"{base}/runs", "experimentrun", {"size": 200}):
            ctx.api_user.query_text("DELETE", f"{base}/runs/{run['id']}")
        code = ctx.api_user.delete(base)
        forget(ctx, "experiments", experience)
        return StepState.ok(f"DELETE {base} → {code}")


# ── 12. infrastructure "ce cluster" ─────────────────────────────────────────────────────────────
def _token_from_kubeconfig(value: str | None) -> str | None:
    """The token carried by a `base64:<yaml>` kubeconfig — or None if it cannot be read.

    Serves to answer ONE question: is the stored token still that of the ServiceAccount?
    Comparing whole kubeconfigs does not answer that one (comment header rewritten at
    every generation, base64 possibly re-encoded on the API side).

    Two `None` are equal: if neither can be read, we do not PATCH — we do not
    rewrite the prod of a demo on a comparison we could not make.
    """
    if not value:
        return None
    file_content = value
    if file_content.startswith("base64:"):
        try:
            file_content = base64.b64decode(file_content[len("base64:") :]).decode("utf-8", "replace")
        except Exception:  # noqa: BLE001 — an unreadable value is no reason to fail
            return None
    for line in file_content.splitlines():
        stripped = line.strip()
        if stripped.startswith("token:"):
            return stripped[len("token:") :].strip()
    return None


def _kubeconfig_for_api(ctx: Context) -> str:
    """The kubeconfig as `graal-api` must receive it: `base64:<content>`, server rewritten.

    Two traps, both measured on 2026-09-26:

    1. **`withStaticKubeconfigAsYaml` does NOT accept cleartext YAML.** Without the
       `base64:` prefix, the string is treated as a **Spring resource location** and
       `POST /jobs/{id}/runs` ends with a 500:
       `FileNotFoundException: ReactiveWebContext resource [# Generated by dev/k3d/up.sh …`.
       That is: the whole kubeconfig displayed as a file name that cannot be found.
    2. **The kubeconfig server is seen from `graal-api`, not from the host.**
       `dev/k3d/graal-api.kubeconfig` points at `127.0.0.1:<host port>`; when the API runs
       in a container attached to the `k3d-graal` network (`dev/api-image.sh`), it is
       `https://k3d-graal-serverlb:6443`. Same rule and same default value as
       `run_kubeconfig_b64` of `dev/smoke/smoke.sh`; overridden by `GRAAL_RUN_K3D_SERVER`.
    """
    file_content = ctx.options.kubeconfig.read_text(encoding="utf-8")
    server = env_get("GRAAL_RUN_K3D_SERVER") or "https://k3d-graal-serverlb:6443"
    file_content = re.sub(
        r"^(\s*server: ).*$", lambda m: m.group(1) + server, file_content, flags=re.MULTILINE
    )
    return "base64:" + base64.b64encode(file_content.encode("utf-8")).decode("ascii")


class InfrastructureStep(Step):
    item_name = "infrastructure ce-cluster (required by createRunForJob)"

    def _find(self, ctx: Context) -> dict | None:
        return ctx.api_user.find("/infrastructures", "infrastructure", name=INFRA_NAME)

    # The job identity reads `unseal.properties` at the startup of each pod, and `getFile` resolves
    # the run's infrastructure THROUGH the application port, hence under RBAC: without `/infrastructure/read`,
    # measured on 2026-09-28, 400 `[UNAUTHORIZED] … /infrastructure/read on infrastructure …` — the
    # third lock after `/job/read` and `/secret/read`, and the job ends with S3 ACCESS_DENIED.
    PERMISSION_READ = "/infrastructure/read"

    def _identity_permission(self, ctx: Context, infra: dict, put: bool) -> str | None:
        """Returns None if the job identity can read the infrastructure (after setting it if `poser`),
        otherwise the reason. No identity (job not created yet): nothing to require."""
        identity = JobStep._identity(ctx, create=False)
        if not identity:
            return None
        if put:
            assign_if_permission_missing(
                ctx, ROLE_INFRASTRUCTURE_READER, "client", identity["id"],
                "infrastructure", infra["id"], self.PERMISSION_READ,
            )
        if _permission_covered(
            permissions(ctx, "infrastructure", infra["id"], "client", identity["id"]), self.PERMISSION_READ
        ):
            return None
        return "job identity without /infrastructure/read (unseal.properties would return 400)"

    def _agent_permission(self, ctx: Context, infra: dict, put: bool) -> str | None:
        """R2.1: the `agent-mcp` Application no longer inherits from claire. The MCP's `run_job` lists
        `/infrastructures` (filtered by `/infrastructure/read`) then `createRunForJob` requires
        `/infrastructure/read` on the target: without Infrastructure Reader, act 7 ends with a 400.
        No application (step not run yet): nothing to require."""
        application = ctx.api_user.find("/applications", "application", name=APPLICATION_NAME)
        if not application:
            return None
        if put:
            assign_if_permission_missing(
                ctx, ROLE_INFRASTRUCTURE_READER, "client", application["id"],
                "infrastructure", infra["id"], self.PERMISSION_READ,
            )
        if _permission_covered(
            permissions(ctx, "infrastructure", infra["id"], "client", application["id"]), self.PERMISSION_READ
        ):
            return None
        return "agent-mcp application without /infrastructure/read (run_job would return 400)"

    def verify(self, ctx: Context) -> StepState:
        infra = self._find(ctx)
        if infra:
            ctx.ids["infrastructure"] = infra["id"]
            missing_item = self._identity_permission(ctx, infra, put=False) or self._agent_permission(ctx, infra, put=False)
            if missing_item:
                return StepState.absent(f"{infra['id']} : {missing_item}")
            return StepState.ok(f"{infra['id']} ({infra.get('type')}), Infrastructure Reader for the job identity")
        if not ctx.options.kubeconfig and not ctx.options.in_cluster:
            return StepState.blocked(
                "12",
                "--kubeconfig (graal-api outside the cluster) or --in-cluster (graal-api inside the cluster)",
            )
        return StepState.absent("infrastructure missing")

    def apply(self, ctx: Context) -> StepState:
        state = self._apply(ctx)
        infra = self._find(ctx) if state.status == "ok" else None
        if infra:
            missing_item = self._identity_permission(ctx, infra, put=True) or self._agent_permission(ctx, infra, put=True)
            if missing_item:
                return StepState.failure(f"{infra['id']}: {missing_item} after assignment")
        return state

    def _apply(self, ctx: Context) -> StepState:
        state = self.verify(ctx)
        if state.status == "absent" and self._find(ctx):
            # Only the identity's permission is missing: `apply` sets it, the infrastructure is there.
            state = StepState.ok("Infrastructure Reader set for the job identity")
        if state.status == "ok" and ctx.options.kubeconfig is not None:
            # ⚠️ IDEMPOTENT DOES NOT MEAN "DO NOTHING".
            #
            # The infrastructure carries a COPY of the kubeconfig of the `graal-api` ServiceAccount. A
            # `helm uninstall` re-creates that SA with another uid and expires the stored token: the next
            # `POST /jobs/{id}/runs` then ends with a 500, that is, act 4 of the demo.
            # `dev/k3d/platform/up.sh` warns to "re-create it" and points to this step — which
            # returned ✔ without looking at anything.
            #
            # ⚠️ AND THE PATCH ONLY STARTED WORKING ON 2026-09-27. Before,
            # `updateInfrastructure` wrote only 8 of the 16 creation columns — neither `location`,
            # nor `country`, nor `labels`, nor `target` — while returning 200 with the requested value.
            # A PATCH of the kubeconfig therefore displayed "refreshed" without refreshing anything. Fixed in
            # the same breath as this step; smoke check **A11** guards it.
            #
            # ⚠️ We compare THE TOKEN, not the file: the kubeconfig carries a comment header
            # rewritten at every generation, and the API may re-encode the base64 — comparing the strings
            # would return "different" every time, hence a PATCH at every pass of the seed.
            #
            # We read the SINGLE-ITEM GET, out of caution and not because the list would lie: a first
            # measurement of 2026-09-27 had concluded that the list returned a different `target`, and
            # it was WRONG — both commands were about two different infrastructures
            # (`ce-cluster` and `k3d (smoke)`, the list order not being stable). Checked
            # afterwards id by id: `target` is identical, and both reads share the same
            # mapper. The single-item GET remains the right reflex here: it pins the identifier.
            infra = self._find(ctx)
            if infra:
                unit_price = (
                    ctx.api_seed.get(f"/infrastructures/{infra['id']}", "infrastructure") or infra
                )
                expected_value = _kubeconfig_for_api(ctx)
                if _token_from_kubeconfig(
                    (unit_price.get("target") or {}).get("kubeconfig")
                ) != _token_from_kubeconfig(expected_value):
                    ctx.api_seed.patch(
                        f"/infrastructures/{infra['id']}",
                        "infrastructure",
                        [{"op": "replace", "path": "/target/kubeconfig", "value": expected_value}],
                    )
                    reread = (
                        ctx.api_seed.get(f"/infrastructures/{infra['id']}", "infrastructure") or {}
                    )
                    if _token_from_kubeconfig(
                        (reread.get("target") or {}).get("kubeconfig")
                    ) != _token_from_kubeconfig(expected_value):
                        # We do not say "refreshed" without having read it back. That is the whole lesson of the day.
                        return StepState.failure(
                            f"{infra['id']}: the kubeconfig PATCH returned 200 and reading it back "
                            "still shows the old token — delete then recreate "
                            "(seed.py --steps infrastructure --reset, then a new pass)"
                        )
                    return StepState.ok(
                        f"{infra['id']} ({infra.get('type')}) — kubeconfig REFRESHED and READ BACK "
                        "(the ServiceAccount had changed)"
                    )
            return state
        if state.status != "absent":
            return state
        if ctx.options.in_cluster:
            # graal-api runs INSIDE the cluster (dev, prod): token of its SA, Role `graal-scheduler`
            # on `graal-run`. No kubeconfig stored in the database, so nothing to refresh or to leak
            # (review RT-02) — the shape the console form also creates.
            target: dict = {"type": "kubernetes", "mode": "in-cluster"}
            location_url, flag = "the cluster that hosts graal (in-cluster, graal-run)", "--in-cluster"
        else:
            assert ctx.options.kubeconfig is not None
            target = {
                "type": "kubernetes",
                "kubeconfig": _kubeconfig_for_api(ctx),
                "context": ctx.options.k8s_context,
                # `kubeconfig`, NOT `namespace`: see `DefaultKubernetesClientFactory.getConfig`
                # (modes `kubeconfig`, `in-cluster`, `frompod`; any other → 500 at the first run).
                "mode": "kubeconfig",
            }
            location_url, flag = "local workstation (k3d)", "--kubeconfig"
        infra = ctx.api_seed.post(
            "/infrastructures",
            "infrastructure",
            {
                "name": INFRA_NAME,
                "type": "kubernetes",
                # `country` and `location` are NOT NULL in the database and optional in the contract: omitting
                # them returns an anonymous 500 (measured on 2026-09-26, `null value in column
                # "location"`). Same family as tenant.type/sku. We fill them in — they describe
                # a real place, and act 1 of the demo talks precisely about "your" cluster.
                "country": "fr",
                "location": location_url,
                "description": f"The cluster that hosts graal (demo) — {MARKER} {flag}",
                "target": target,
                "allowed_instance_types": [
                    "Standard_Development_D0_v1",
                    "Standard_Development_D1_v1",
                    "Standard_Development_D2_v1",
                ],
            },
        )
        record_note(ctx, "infrastructures", infra)
        ctx.ids["infrastructure"] = infra["id"]
        return StepState.ok(f"created: {infra['id']}")

    def delete(self, ctx: Context) -> StepState:
        infra = self._find(ctx)
        if not infra:
            return StepState.absent("already absent")
        if not is_ours(ctx, "infrastructures", infra):
            return spared(f"infrastructure {infra['id']}", "infrastructure ce-cluster")
        # `api_seed`, not `api_user`: the infrastructure is created by the platform token
        # (`apply` above), and `assignForCurrentUser` therefore gives the
        # `Infrastructure Owner` role to THAT principal. claire does not have `/infrastructure/delete` — measured
        # on 2026-09-26: `--reset` ended on `UNAUTHORIZED (400 until backend debt 13, 403 since 2026-10-02)`, and the infrastructure survived
        # the reset. Delete with the identity that created, always.
        code = ctx.api_seed.delete(f"/infrastructures/{infra['id']}")
        return StepState.ok(f"DELETE /infrastructures/{infra['id']} → {code}")


# ── 13. prices (non-zero costs) ───────────────────────────────────────────────────────────────────
class PriceStep(Step):
    """The prices of the instance types, without which `/costs` returns €0.00 (debt 27):
    `init-data-price.csv` of the `graal` context only has its header. The values are those of the
    `local` context of the same changelog (legacy, 2021) — DEMO prices, not a tariff.

    The prices are GLOBAL (no `tenant_id` column, matching by (type, reference) in
    `CostManager`) and reserved to the platform admin: so we go through `api_seed`. `DELETE
    /prices/{id}` is not implemented on the API side: `--reset` leaves them in place, and says so."""

    item_name = "prices of instance types (non-zero costs)"
    depends_on_tenant = False
    # Searched for, not hard-coded: the merge of the modules (C8) has moved it once already, and a fixed
    # path brought the whole seed down (FileNotFoundError, 2026-09-29).
    CSV_GLOB = "**/db/changelog/data/local/init-data-price.csv"

    @classmethod
    def _csv(cls) -> Path:
        backend = SEED_DIR.parent.parent / "backend"
        found_items = [c for c in backend.glob(cls.CSV_GLOB) if "target" not in c.parts]
        if len(found_items) != 1:
            raise FileNotFoundError(f"{cls.CSV_GLOB} under {backend}: {len(found_items)} file(s) found, 1 expected")
        return found_items[0]

    @classmethod
    def _expected(cls) -> list[dict]:
        lines = cls._csv().read_text(encoding="utf-8").splitlines()[1:]
        price_value = []
        for line in lines:
            fields = line.split(";")
            if len(fields) >= 5 and fields[2]:
                price_value.append({"product_type": fields[1].upper(), "product_reference": fields[2],
                             "amount": fields[3], "currency": fields[4]})
        return price_value

    @staticmethod
    def _key_name(p: dict) -> tuple[str, str]:
        return (str(p.get("product_type", "")).upper(), str(p.get("product_reference", "")))

    def _missing(self, ctx: Context) -> list[dict]:
        presents = {self._key_name(p) for p in ctx.api_seed.entries("/prices", "price")}
        return [p for p in self._expected() if self._key_name(p) not in presents]

    def verify(self, ctx: Context) -> StepState:
        missing = self._missing(ctx)
        if missing:
            return StepState.absent(f"{len(missing)} price(s) missing out of {len(self._expected())}")
        return StepState.ok(f"{len(self._expected())} instance type prices (legacy, local context)")

    def apply(self, ctx: Context) -> StepState:
        missing = self._missing(ctx)
        for p in missing:
            code, body = ctx.api_seed.status(
                "POST", "/prices", "price",
                {"product_type": p["product_type"], "product_reference": p["product_reference"],
                 "amount": {"amount": p["amount"], "currency": p["currency"]}},
            )
            if code == 404:
                return StepState.blocked("27", "POST /prices → 404: graal-api image predates the route fix")
            if code not in (200, 201):
                return StepState.failure(f"POST /prices {p['product_reference']} → {code} {str(body)[:150]}")
        state = self.verify(ctx)
        if state.status == "ok" and missing:
            return StepState.ok(f"{len(missing)} price(s) created; {state.detail}")
        return state

    def delete(self, ctx: Context) -> StepState:
        return StepState.ok("global prices kept (DELETE /prices/{id} not implemented, and shared by all tenants)")


# `--steps` names (first word of each `item_name`): data, tenant, storage, users, project, group,
# application, bucket, catalog, DAG, job, low-code, experiment, infrastructure, prices.
STEPS: list[Step] = [
    DataStep(),
    TenantStep(),
    TrialStorageStep(),
    UsersStep(),
    ProjectStep(),
    GroupStep(),
    ApplicationStep(),
    BucketStep(),
    CatalogStep(),
    GraphStep(),
    JobStep(),
    LowCodeS3Step(),
    ExperimentStep(),
    InfrastructureStep(),
    PriceStep(),
]


def execute(
    ctx: Context, action: str, steps: list[Step] | None = None
) -> list[tuple[Step, StepState, float]]:
    """Runs `action` (apply | verify | delete) on each step, in order (reverse for delete).

    As soon as the tenant is missing or blocked, everything that depends on it is marked blocked without being
    attempted: a red that brings nothing more than another red is just noise (smoke A9)."""
    steps = list(steps or STEPS)
    if action == "delete":
        steps.reverse()
        # The tenant and the project, if they exist, must be known BEFORE deleting what they
        # contain: in reverse, job and experiment go before the project. First version: "project
        # missing" on those two steps, then the project deleted — job and experiment orphaned.
        if TenantStep().verify(ctx).status == "ok" and (
            ctx.cfg.trial_mode or _play(ctx, UsersStep(), "verify")
        ):
            _play(ctx, ProjectStep(), "verify")
    results: list[tuple[Step, StepState, float]] = []
    blocked_by = ""
    for step in steps:
        t0 = time.monotonic()
        if blocked_by and step.depends_on_tenant:
            state = StepState.blocked(blocked_by, "without a tenant")
        else:
            state = _play(ctx, step, action)
        if isinstance(step, TenantStep) and state.status in ("blocked", "absent", "failed"):
            blocked_by = state.blocked_by or "11"
        results.append((step, state, time.monotonic() - t0))
        ctx.journal(_row(step, state, time.monotonic() - t0))
    return results


def _play(ctx: Context, step: Step, action: str) -> StepState:
    try:
        return getattr(step, action)(ctx)
    except FeatureDisabled as e:
        return StepState.blocked("11" if "tenant" in e.message else "?", f"501 {e.code} : {e.message}")
    except ApiError as e:
        return StepState.failure(str(e))
    except (StepFailure, TokenRejected, d.Pitfall) as e:
        return StepState.failure(str(e))
    except KeyError as e:
        return StepState.failure(f"missing dependency: {e} (a previous step did not succeed)")


SYMBOLS = {"ok": "✔", "absent": "✘", "blocked": "○", "failed": "✘", "skipped": "·"}


def _row(step: Step, state: StepState, duration: float) -> str:
    by = f" [blocked by {state.blocked_by}]" if state.blocked_by else ""
    return f"{SYMBOLS[state.status]} {step.item_name:<70} {duration:5.1f}s  {state.detail}{by}"
