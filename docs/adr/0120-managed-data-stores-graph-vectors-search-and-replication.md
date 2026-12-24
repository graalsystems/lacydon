# ADR 0120 — Non-SQL managed stores (Neo4j, Qdrant, OpenSearch, Milvus): a `/datastores` resource, replication rendered by graal and bounded by the platform, low-code nodes per engine

**Date**: 2026-11-13 · **Status**: accepted (Vincent, 2026-11-13: "in addition to SQL warehouses, I want to support
other storage technologies: neo4j, milvus… for each integrated technology I want support in the low-code engine.
For technologies that support replication, I want that to be configurable by the platform too";
decisions D1–D4 below, plan approved the same day) · **Scope**: `backend/` (`/datastores` resource, engine SPI, replication policy), `lowcode/`, `web/apps/{console,mcp}`, `runtime-images/datastore-admin` · **Extends**: [ADR 0100](0100-managed-warehouses-in-the-customer-namespace.md)
(location, security and lifecycle of managed resources) · **Amends**: [ADR 0100](0100-managed-warehouses-in-the-customer-namespace.md) §3
("no high availability") for stores only, [ADR 0108](0108-connection-of-every-managed-resource.md)
(Neo4j Community exception) · **Builds on**: [ADR 0018](0018-graal-orchestrates-its-runs-without-crds.md) (no operator),
[ADR 0096](0096-permissions-on-data-resources.md), [ADR 0107](0107-flags-decided-at-run-time-a-prerequisite-for-native.md),
[ADR 0109](0109-jobs-bind-their-connections.md), [ADR 0009](0009-lowcode-stateless-service.md)


## Context

graal only manages **SQL warehouses** (`/datawarehouses`): PostgreSQL, MySQL, MariaDB as a StatefulSet with **one
replica** in the namespace of an infrastructure that is trusted and private to the tenant (ADR 0100), dedicated Trino and Starburst.
ADR 0100 §3 excludes backup and high availability. Nothing in the repository manages a graph, vector or search
database (checked on 2026-11-13: zero occurrences of `neo4j`, `milvus`, `qdrant`, `opensearch` outside registry §3.6, which
mentions Qdrant "as an option" for RAG). The only vector store is the internal RAG in pgvector (ADR 0080).

The "warehouse" model is SQL from end to end: `tables`, `queries`, `rotate`, JDBC, `sql/*` console, `query_sql` MCP
tool. `DataWarehouseManager` (≈ 1,450 lines) already picks the engine with some twenty `instanceof`.

## Vincent's decisions (2026-11-13)

| # | Question | Answer |
|---|---|---|
| D1 | Engines of the first lot | **Neo4j** (graph), **Milvus** and **Qdrant** (vectors), **OpenSearch** (search and vectors) |
| D2 | Replication mechanism | **Multi-replica StatefulSets rendered by graal**, each engine's native replication; neither operator nor CRD (ADR 0018) |
| D3 | Neo4j | **Community** by default (one instance); **Enterprise as BYOL**: cluster configurable if the customer brings their license, otherwise 501 |
| D4 | Level of configuration | **The platform administrator** bounds each engine (enabled, min / max / default replicas and copies), with per-tenant override; **the user** chooses within these bounds; quotas count each replica |

## Decision

### 1. A new resource, `/datastores`, alongside warehouses

Stores are **not** new discriminants of `DataWarehouseOptions`: half of the warehouse operations would make no sense,
and the production warehouse code does not move.

- `DataStore`: `id`, `name`, `description`, `project_id`, `infrastructure_id`, `engine` (`neo4j`, `milvus`, `qdrant`,
  `opensearch`), `family` (`graph`, `vector`, `search`; read-only, derived from the engine), `instance_type`,
  `storage_size`, `storage_class`, `replication { replicas, copies }`, `options` (discriminant `engine`), and set by the
  server: `version`, `status` (`running`, `starting`, `degraded`, `stopped`, `failed`, `unknown`), `endpoints[]`,
  `tls_certificate`, `connection_id`.
- Operations (additive in `merged.yaml`): `GET/POST /datastores`, `GET/PATCH/DELETE /datastores/{id}`
  (`?purge=true` deletes the volumes), `POST /datastores/{id}/start|stop`, `GET /datastores/{id}/logs`,
  `GET /datastores/{id}/inspect` (labels, collections or indexes). A `PATCH` of `replication.replicas` means
  scaling.
- Permissions `/datastore/create|read|edit|delete` on the tenant (ADR 0096, same roles as warehouses);
  `ManagedResource.DATASTORE` and `DataConnection.data_store_id`: each store attached to a project has its managed
  connection (ADR 0108); quota `datastores.max`.
- **Location**: exactly that of ADR 0100 §1 (trusted Kubernetes infrastructure, private to the tenant, own
  namespace; otherwise 400 `INFRASTRUCTURE_WORKLOAD_UNSUPPORTED`), via `RelayedWorkloads.managedRefusal` with a new kind.
- **501**: an engine switched off or unavailable (image missing or outside Harbor) answers 501 `datastore.<engine>`;
  Neo4j Enterprise without an attested license, 501 `datastore.neo4j-enterprise`; an operation not yet delivered, 501
  `datastore.<engine>.<operation>`.

### 2. An engine SPI, alongside the warehouse adapters

- Port `DataStoreSchedulerAdapter` (`prepare`, `create`, `scale`, `start`, `stop`, `delete`, `findStatus`), a single
  adapter `KubernetesDataStoreSchedulerAdapter`. It reuses as they are the utilities of
  `KubernetesManagedDatabaseSchedulerAdapter`; warehouses are not refactored in this workstream.
- SPI `DataStoreEngine`, one bean per engine, gathered by `DataStoreEngineRegistry`: identity and family, reason for
  unavailability, replication capability (maximum replicas, copies, scale-down mode), client and peer ports,
  accounts, templates and model, administration Job, connection type, footprint for quotas.
- Common templates `datastore.service` (ClusterIP), `datastore.headless` (`publishNotReadyAddresses: true`),
  `datastore.network-policy` (client ports from graal-api and the tenant's runs; peer ports between members of the
  store only), and one `datastore.<engine>.statefulset` per engine, with **`podManagementPolicy: Parallel`**: with
  `OrderedReady`, pod 0 waits for a quorum that never comes.
- Rendering order taken from the dedicated Trino: StatefulSet at zero replicas, then Services, NetworkPolicy and Secrets
  (owned by the StatefulSet), then scaling. No pod without its policy.
- graal-api administers the engines over HTTP (`WebClient`, self-signed certificate pinned); no new Java dependency.
  Superuser actions (accounts, draining, removing a node) go through a Job or a container
  in the customer's namespace (image `runtime-images/datastore-admin`, non-root, frozen script): the superuser never
  leaves that namespace (same rule as warehouses).

### 3. Replication bounded by the platform

- **Policy**: table `s_system.datastore_engine_policy (engine, tenant_id NULL = default, enabled, min_replicas,
  max_replicas, default_replicas, max_copies, editions, licence_reference, licence_attested_by, licence_attested_at)`,
  read tenant first then default, like quotas. API `GET /datastore-engines` (effective policy and reasons
  for unavailability, for everyone); `PUT /datastore-engines/{engine}` and `PUT/DELETE
  /tenants/{tenantId}/datastore-engines/{engine}` reserved to the platform administrator (like
  `/instance-types`). Images and switches stay in `application.yml` (`graal.datastore.<engine>.*`).
- **Validation**: `min ≤ replicas ≤ min(max, engine capability)` and `copies ≤ replicas`, otherwise 400
  `DATASTORE_INVALID` naming the field.
- **Quotas**: sum of replicas × instance type (plus sidecar containers) within `runs.cpu.max` /
  `runs.memory.max`, checked at creation, at `start` and on the delta of a scale-up; a stopped store
  drops out of the sum.
- **Scaling**: scale-up in place. Scale-down one step at a time (drain by Job, remove the replica, delete the
  PVCs of the removed ordinals, without which an old cluster state comes back) behind the runtime flag
  `datastore.scale-down` (ADR 0107), 501 as long as it is not proven on k3d. Stop / resume: 0 ↔ N.

| Engine | License | v1 replication | Rendering and limits |
|---|---|---|---|
| Qdrant | Apache 2.0 | `replicas` = peers (Raft); `copies` = default `replication_factor` of collections | `*-unprivileged` image; pod 0 with `--uri`, the others with `--bootstrap` via the headless; p2p over TLS. No automatic shard rebalancing in open source |
| OpenSearch | Apache 2.0 | `replicas` = nodes (1, or 3 and more; 2 refused, no quorum); `copies` → index template `auto_expand_replicas` | Always in cluster mode (seed hosts on the headless); security plugin, bcrypt users in the Secret, shared certificate. **`node.store.allow_mmap: false`**: `vm.max_map_count` cannot be set under PSA restricted. Deviation (review of 2026-11-14): `transport.enforce_hostname_verification` stays `false`, because at `true` it has no measured effect on 2.19.3 (cluster formed even with a certificate none of whose SANs cover the nodes); a peer authenticates with the store's own certificate, the only authority, in mutual TLS, subject = `nodes_dn` |
| Neo4j Community | GPLv3 | none (one replica) | No RBAC: no read-only account (see §5) |
| Neo4j Enterprise | commercial, BYOL | `replicas` = servers (3 to 7); `copies` = primaries (1 or 3), the rest as secondaries | `NEO4J_ACCEPT_LICENSE_AGREEMENT` set only if an attestation exists for this tenant; `LIST` discovery on the headless; drain `DEALLOCATE` then `DROP SERVER` |
| Milvus | Apache 2.0 | **none in v1**: standalone, policy `max_replicas = 1` | Distributed mode (etcd, object storage, message queue) is out of v1; derived image if the official image requires root |

### 4. Low-code: one connector and two nodes per family, Pandas and PySpark

- Connectors `neo4j`, `milvus`, `qdrant`, `opensearch`. The DAG carries **the id of the project's connection**, never a
  host or a secret: the low-code engine stays stateless and secretless (ADR 0009).
- graal-api derives from each cited connection an **implicit binding** (ADR 0109, `ConnectionBindings`):
  `LOWCODE_CONN_<ID>_URI/_USER/_PASSWORD` and the pinned certificate as a file; a write receives the write
  account if the job's identity has `/datastore/edit`. An unknown connection or one of the wrong type: 400 `JOB_INVALID`.
- Nodes in **closed form** (no free Cypher or DSL; all values go through `codegen.py`, rule 9):
  Neo4j `nodes` / `relationships` on read, parameterized `UNWIND … MERGE` on write; Milvus and Qdrant read by
  collection, fields, filter (existing operator tree), limit, and write by id / vector columns, dimension,
  metric, mode; OpenSearch read by index, fields, `bool` filter, `search_after`, `_bulk` write with
  optional `knn_vector`.
- New column type **`vector`** (float32, fixed dimension).
- The generated code calls `graal_runtime.py` (`neo4j_*`, `milvus_*`, `qdrant_*`, `opensearch_*`) in **REST via
  `requests`**, already locked in the images: no new package in `runtime-images/python` or `spark-py`.
- Languages: Pandas, and PySpark through the driver; the other six refuse explicitly (`check_io`). Lineage
  `neo4j://`, `milvus://`, `qdrant://`, `opensearch://`.
- Deferred: `vector_search` task and `embed` node through the LLM gateway (ADR 0080).

### 5. Exception to ADR 0108: Neo4j Community

Neo4j Community has no role-based access control: there is only one account. The managed connection of a Neo4j
Community therefore carries that account and is only handed to identities that have `/datastore/edit` on the store; graal-api
opens it in a `READ` session for `inspect`. Neo4j Enterprise has its `graal_ro` / `graal_rw` accounts like the others.

**Clarification of 2026-11-14 (security review)**: the managed connection of a store no longer carries ANY secret; all the
accounts of a store are HELD secrets (`datastore_read`, `datastore_write`, `datastore_admin`), which no
`/secret/read` path opens. A run receives the read account under `/datastore/read`, the write account under `/datastore/edit`;
the single account of Neo4j Community is held under the write label (no read secret) and is only handed over under
`/datastore/edit`, reads included.

## Lots

| # | Lot | Required evidence |
|---|---|---|
| 1 | This record | `docs/check-adr.sh` green |
| 2 | Backend foundation without engines: entity, changelog, permissions, quotas, policy and its API, contract, SPI, generic adapter (every engine in 501) | `mvnw verify`, `OpenApiContractCoverageTest`, manager, policy and quota tests |
| 3 | **Qdrant pilot** on the platform side (1 and 3 peers, TLS, keys, managed connection, `inspect`) | template compliance (engine × {1, 3}), mock objects, **real run on k3d in PSA restricted** with only the `graal-scheduler` Role |
| 4 | Qdrant in low-code, `vector` type, implicit bindings, console editor | `pytest tests/unit`, ruff, testcontainers e2e, `lowcode-dag-check.py` |
| 5 | Console (`$tenant/datastores/*`, policy screen) and MCP tools (`list/get/create/scale/start/stop_datastore`) | typecheck, lint, Playwright smoke, screenshot, MCP tests |
| 6 | OpenSearch | like 3 and 4 |
| 7 | Neo4j Community, then Enterprise BYOL | like 3 and 4; Enterprise on k3d with an evaluation license only |
| 8 | Milvus standalone | like 3 and 4 |
| 9 | Scale-down per engine | k3d: 3 → 2 without data loss |
| 10 | `backend/CLAUDE.md`, `lowcode/CLAUDE.md`, deviations register (one line per engine and per limit), `docs/etat.md`, handoff | — |
| 11 | the operator's infrastructure: check that the customer namespace Role covers `statefulsets`, `persistentvolumeclaims`, `jobs`, and that Kyverno admits the images and pod names | checks of the operator's infrastructure (Vincent's action) |

## Consequences

- SQL warehouses do not change; the contract loses nothing (new resource and operations only).
- "Configurable replication" is real for Qdrant, OpenSearch and Neo4j Enterprise, **absent** for Neo4j
  Community and Milvus v1: the deviations register and the site say so (rule 6, ADR 0023). No claim of high
  availability (positioning, "HA / SLA" line) until a k3d run has shown the loss of a pod without loss of
  service.
- Weight matters: the default run quota is 4 vCPU / 16 GB; a three-node OpenSearch consumes it almost
  by itself. The console shows the cost before creation.
- OpenSearch without mmap is slower; an infrastructure field "tuned nodes" could reopen it.
- Neo4j BYOL relies on an **attestation** by the administrator (reference, author, date), not on a technical
  verification of the license.
- Not yet measured: that the per-namespace egress rule of bindings (ADR 0109) reaches all the pods of a
  StatefulSet behind its Service under the paved road's CNI; the first k3d run of lot 3 measures it.

## What would change our mind

- An operator provided by the operator's infrastructure in customer namespaces (Neo4j operator, Milvus Operator): it would come
  behind a flag, **in addition to** the path rendered by graal (ADR 0018), for Milvus distributed mode first.
- A customer request for distributed Milvus: etcd ×3, the managed bucket as object storage, and Milvus 2.6's embedded
  message queue, to be rendered as StatefulSets — a workstream of its own.
- A need for free Cypher or DSL queries in low-code: it would require a safety rule at the level of rule 9
  (parameterized queries only, clause allowlist), not a text field.
