# dev/seed — the demo seed, idempotent, against the API

One command puts the platform in the starting state of the scenario (`docs/strategy/demo-scenario-v0.md`
§1 "What the seed prepares"); replaying it changes nothing; `--check` says whether the state is there; `--reset`
removes what the seed created, and nothing else. Everything goes through the REST contract (`backend/protocol/…/merged.yaml`),
except the data, uploaded directly to S3 (see "What it creates").

```sh
uv run dev/demo-data/fetch.py --start-year 2019 --end-year 2026   # once: ODRÉ → dev/data/ (84 MiB, ≈4 min)
GRAAL_DEMO_PASSWORD='…' dev/seed/seed.py --api http://localhost:8080   # the seed
dev/seed/seed.py --api http://localhost:8080 --check               # nothing is created, exit code = state
dev/seed/seed.py --api http://localhost:8080 --reset               # deletes what the seed created
dev/seed/preflight.sh http://localhost:8080                        # seed + --check + smoke (scenario §6, T-60)
```

Python 3.13 under `uv` (`pyproject.toml`: httpx, boto3, pyarrow, numpy); `uv run pytest` (the 7 traps,
without network); `uv run ruff check .`.

## Options

| Option | Effect |
|---|---|
| `--api URL` | graal-api (default `http://localhost:8080`) |
| `--tenant ID` | demo tenant (default `energie-demo`). **`graal-admin` = trial mode**: no tenant or user creation, `platform-admin` plays claire, the S3 bucket is called `graal-admin` |
| `--check` / `--reset` | verify without creating / delete what the seed created |
| `--without-data` · `--keep-data` · `--without-csv` | do not touch S3 · `--reset` keeps S3 · do not upload the raw 2025 CSV (38 MiB) |
| `--open-grant` | **dev only**: if the `password` grant of `graal-ui` is closed on the realm, open it through the `master` admin (same gesture as `bootstrap.sh --direct-grants`) |
| `--measure-run` | `POST /jobs/{id}/runs` is attempted and its code quoted; the run created, if any, is deleted |
| `--kubeconfig F [--k8s-context C]` | create the `ce-cluster` infrastructure (otherwise: blocked by workstream 12) |
| `--reset-tenant` | `--reset`: also delete the tenant **and its realm** — refused if the tenant does not carry the seed's mark |
| `--reset-force` | `--reset`: delete even without the mark (trial tenant you are sure of; does not lift the tenant protection) |
| `--steps a,b` | subset of steps (name prefixes) |

Exit codes: `0` everything in place · `1` an object is missing or failed · `2` (seed) a step is blocked by a
workstream · `3` (`--check`) the demo tenant is absent. A ○ (blocked) is not a red in `--check`:
it is a pending decision, like A5 of the smoke.

## Variables

| Variable | From where | Role |
|---|---|---|
| `GRAAL_DEMO_PASSWORD` | environment (or `dev/.env`) | password of `claire` and `admin-demo` — **never written** by the seed |
| `GRAAL_SEED_CLIENT_SECRET`, `PLATFORM_ADMIN_PASSWORD`, `KEYCLOAK_ADMIN_USERNAME/PASSWORD`, `KEYCLOAK_URL` | `dev/.env` (set by `dev/keycloak/bootstrap.sh`) | `graal-seed` machine token; trial mode; `--open-grant` |
| `S3_ACCESS_KEY`, `S3_SECRET_KEY`, `GRAAL_S3_PORT` | `dev/.env`, otherwise `docker compose config` | SeaweedFS — same source of truth as `dev/lib/common.sh`, nothing copied |
| `GRAAL_SEED_S3_ENDPOINT` | optional (default `http://localhost:<GRAAL_S3_PORT>`) | where the **seed** writes the data from; on the `dev` cluster: the Ceph RGW `http://10.0.40.1` |
| `GRAAL_SEED_S3_ENDPOINT_INTERNAL` | optional (default `http://seaweedfs:8333`) | the S3 endpoint **as seen by the API** (compose network of `dev/api-image.sh`); on k3d: `http://host.k3d.internal:8333` |
| `GRAAL_SEED_BUCKET` | optional (default = tenant name) | name of the S3 bucket |
| **written**: `GRAAL_MCP_CLIENT_ID`, `GRAAL_MCP_CLIENT_SECRET`, `GRAAL_MCP_REALM`, `GRAAL_MCP_TENANT` | → `dev/.env` (chmod 600, gitignored) | the `agent-mcp` application; removed by `--reset` |

| `GRAAL_SEED_USER` | optional (default `claire`) | who holds the user token; useful when `claire` already exists with an unknown password |

`dev/.env` is read **key by key**, never sourced; the explicit environment always wins.

## `--reset` deletes ONLY what the seed created

Every object created is **marked** twice: the mention `created by dev/seed` in its `description`, and its
identifier in `dev/data/seed-etat-<tenant>.json` (gitignored). `--reset` requires one of the two and
**spares** everything else: a namesake (`claire` of another workstream), a project found by name, a
tenant it did not create. The tenant is never deleted without `--reset-tenant`, and never if it
is not marked.

Why this luxury: without these guardrails, the seed destroyed objects of another workstream (see
`docs/handoff/J3-14.md` §"what I broke"). The double marking is necessary because
`GET /users` returns `description: null` — the backend does not persist it — and because an object found
by name is not necessarily ours.

## What it creates (in order), and how it is verified

| # | Object | How | Idempotence (`--check`) |
|---|---|---|---|
| 1 | `s3://<bucket>/raw/eco2mix/year=YYYY/`, `raw/temperature/year=YYYY/` (Parquet zstd, 4 regions, daily mean, 2019→2026), `raw/eco2mix-brut/…-2025.csv`, **`curated/` emptied** | **direct S3** (boto3 → SeaweedFS) — not `POST /buckets/{id}/data`: the API only uploads as multipart from the console, and 39 MiB have no business in its process. An object is only sent again if its MD5 differs from the ETag in place | 16 expected keys + `curated/` empty |
| 2 | Tenant `energie-demo` | `GET /tenants` then `POST /tenants` (`graal-seed` token, `X-Tenant: graal-admin`) | by `id` |
| 3 | Users `claire` (Tenant Privileged + Bucket Owner) and `admin-demo` (Tenant Administrator) | `POST /users` then `POST /assignments` (`graal-seed` token, `user` principal) | by `username`; permissions by `GET /permissions` |
| 4 | Project `previsions` | `POST /projects` by **claire** (`password` token on `graal-ui` of the tenant realm — a machine token returns `MISSING_OWNER`) | by `name` |
| 5 | Group `data-team` + Project Contributor on `previsions` | `POST`/`DELETE /groups` by `admin-demo` (`/group/create` and `/group/delete` since lot E: Tenant Administrator only), `POST /assignments` (`group` principal) | by `name`; `GET /permissions` |
| 6 | Application `agent-mcp` + Project Contributor (not Owner: "without a deletion tool") | `POST /applications` by claire (creates the Keycloak client whose `clientId` = the application id), secret → `dev/.env`, `POST /assignments` (`client` principal, id = the application id, cf. `AbstractRbacService`) | by `name`; `dev/.env`; `GET /permissions` |
| 7 | Bucket declared to graal (`uri` of type `s3`, internal endpoint) | `POST /buckets` by claire | by `name` |
| 8 | Catalog: `raw` layer, `energie_demo` database, tables `eco2mix` (14 fields) and `temperature` (7) | `/layers`, `/layers/raw/databases`, `…/tables`, `…/fields` — the descriptions quote the **measured coverage** (trap 6) | by `technical_name`, field by field |
| 9 | DAG `previsions-conso-temperature` at 80% (2 S3 reads, join, filter; **missing** aggregation and Parquet write — act 3) | `POST /graphs`, `metadata.flow` in the console format (`web/apps/console/src/features/editor/graph-flow.ts`), `compatible_framework` | by `name`, 4 nodes |
| 10 | Identity `previsions-runner` + job `job_conso_temp` (python, `options.file`, `identity_id`) | `POST /identities`, `POST /libraries` (multipart: the code `jobs/job_conso_temp.py`), `POST /projects/{id}/jobs` | by `name` |
| 11 | Experiment `previsions-conso` + 2 runs with `rmse`/`r2` metrics | `POST …/experiments`, `…/runs`, `…/metrics?key=&value=&step=&timestamp=` | by `name`, ≥ 2 runs |
| 12 | Infrastructure `ce-cluster` | `POST /infrastructures` (`graal-seed` token → global infrastructure) — only with `--kubeconfig` | by `name` |

`jobs/job_conso_temp.py` is **runnable outside graal** (proof no. 1 of positioning §5.2): pyarrow
only, S3 through the environment (`AWS_ACCESS_KEY_ID`, `AWS_SECRET_ACCESS_KEY`, `GRAAL_S3_ENDPOINT`, `GRAAL_BUCKET`).
Measured on 2026-09-25 against SeaweedFS: 10,808 rows joined, 360 region×month rows written under
`curated/conso_temperature/` in 2.0 s; the next seed purged `curated/` (8 objects), as expected.

## The seven traps of the dataset (`graal_seed/data.py`, one test each)

| # | Trap (scenario §1) | Handling | Measured on the real data (2019→2026) |
|---|---|---|---|
| 1 | CSV `;` + UTF-8 BOM | `read_raw_csv` removes the BOM, `delimiter=';'`, assertion on the first column | the raw 2025 CSV (210,240 rows) reads, `eolien` typed as text |
| 2 | `eolien` as text with `ND` | `cast_wind`: `ND` → null, `int64` cast, count of `ND` verified | 0 `ND` in the Parquet files (already cast by `fetch.py`); handled on the raw CSV |
| 3 | UTC `date_heure` ≠ local `date`+`heure` | aggregation on `date` (local); the 8 yearly files are **concatenated then repartitioned by local year**: the ODRÉ exports are split on UTC, the 2019 file contains the first local hour of 2020 | 34,568 rows would change day if aggregated on UTC |
| 4 | `nature` definitive / consolidated | `dedoublonner_nature`: one row per (region, `date_heure`), definitive first | 420,808 definitive (→ 2024-12-31) / 104,816 consolidated (2025 → 2026-06-30); 64 duplicates — all at the switch to summer time (02:00 and 03:00 local, same UTC instant, same values) |
| 5 | `column_30` | `drop_residual_columns` + `verifier_schema` (the produced schema = the schema declared in the catalog) | 0 leftover columns in the Parquet files |
| 6 | wrong portal record | measured `coverage`, quoted in the table descriptions | éCO2mix 2019-01-01 → 2026-06-30; temperatures 2019-01-01 → 2026-08-30 |
| 7 | 2.8 M rows at a 30 min step | `filter_regions` (11, 44, 53, 76) + `aggregate_by_day` (48 steps/day, 46 at the time change) | 1,577,064 rows → 10,952 days×regions; 39.0 MiB uploaded (of which 38.4 of raw CSV) in 18 s |

Type discrepancy also observed: `code_insee_region` is `int64` in the temperature export and `string` in
éCO2mix — aligned as two-digit text, otherwise the join of act 3 would return zero rows.

## What it does not create (and why)

- **The tenant, as long as workstream 11 has not delivered**: `POST /tenants` → `501 feature_disabled / tenant-secret-store`.
  Everything that depends on it is marked ○ "blocked by 11" without being attempted. `--check` then returns 3, and S1 of the smoke is ○.
- **The bucket declaration** (`POST /buckets`): same 501 — the S3 keys of a bucket go through the tenant's
  secret store. The data itself is in place (direct S3).
- **The job's library**: `POST /libraries` → `400 TENANT_CONFIGURATION_ERROR` as long as the
  `libraries-blob-storage-*` metadata of the tenant is not set (provisioning, workstream 11). The job is created without it.
- **The run**: `POST /jobs/{id}/runs` → 500 "Need at least an infrastructure or a device" (workstream 12).
- **`claire`'s membership in the `data-team` group**: the contract has no membership route or table
  (`Group` without members, `Principal` = `Identity | User`); RBAC does not evaluate groups. The group's
  assignment exists, it is decorative.
- **The parameters of experiment runs**: `POST …/params` → 500 (the SQL query requires `step` and `timestamp`,
  which the route does not have). Metrics go through (200); the parameters are in the run description.
- **Nothing is ever written into a file tracked by git**: the only secret produced (`agent-mcp`) goes into `dev/.env`.

Backend defect to report (out of scope, measured): `GET /assignments` returns 400 as soon as an assignment has
a `client` or `group` principal (`RoleManager : Unknown principal type client`). The seed therefore checks
permissions through `GET /permissions` and keeps the identifiers of the assignments it creates in
`dev/data/seed-etat-<tenant>.json` (gitignored) so it can delete them on `--reset`.

## See also

`../demo-data/README.md` (the sources, the Etalab license, the attribution) · `../smoke/smoke.sh` (S1) ·
`docs/handoff/J3-14.md` (the workstream report) · `docs/strategy/demo-scenario-v0.md` §1 and §6.
