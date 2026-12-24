# ADR 0126 — Ecphoria, fifth managed store: client keys declared by fingerprint, binding to a job, TLS by operator setting

**Date**: 2026-12-12 · **Status**: accepted (Vincent, 2026-12-14; "knowledge at scale" workstream: a document index
managed by the platform, fed by the pipeline of [ADR 0127](0127-document-corpus-pipeline.md)) ·
**Scope**: `backend/` (`EcphoriaEngine` engine, options, job binding, key PATCH), `deploy/graal` (chart), console,
MCP server, contract (additive) · **Completes**: [ADR 0120](0120-managed-data-stores-graph-vectors-search-and-replication.md)
(non-SQL managed stores: one more engine, same SPI) and [ADR 0109](0109-jobs-bind-their-connections.md) (job
bindings: one more connection type) · **Builds on**: [ADR 0108](0108-connection-of-every-managed-resource.md) (one
connection per managed resource)

## Context

The four engines of ADR 0120 (Neo4j, Qdrant, OpenSearch, Milvus) meet graph, vector and full-text
search needs. What is missing is a store for a **document memory with hybrid search** (lexical and vector),
filtered by the permissions of each document, which an external client queries on behalf of its users. Ecphoria
is an engine of this kind, in a single binary (embedded DuckDB, vector index, SQLite), that speaks HTTP and Raft. Its
clients (agents, assistants) live outside the platform: **an external client**, which the platform does not know and whose
secrets it must not hold.

## Decision

**Ecphoria becomes the fifth managed store engine** (`engine: ecphoria`), of the **`search`** family (with OpenSearch).
It is created, described, stopped, restarted and deleted through the `/datastores` resource of ADR 0120, with the same
replication policy. Its project connection is of type `ecphoria` and **`MANAGED_ONLY`**: it is not declared by
hand, only the platform creates it with the store (ADR 0108).

### 1. What the platform renders

| Object | Content |
|---|---|
| StatefulSet | an `ecphoria-server` binary, uid 1000, PSA `restricted`, read-only root (writes under `/data`, the volume, and `/tmp`), one `data` volume per node with `Retain` policy. REST and MCP on 8432; Raft group (9433) **only** beyond one replica (1, 3, 4 or 5 replicas; 2 refused: no quorum); no copies to choose, each replica holds the whole log |
| Store Secret | five keys: `admin-api-key`, `write-api-key`, `read-only-api-key` (the three **generated** keys, which the platform holds), `gateway-api-keys` (what the pod reads) and `cluster-secret` (shared secret of the Raft RPCs, derived from the administration key) |
| `gateway-api-keys` | **fingerprints only**: `sha256:<hex>@default:<role>`, one per generated key (`admin`, `writer`, `reader`) and one per declared client key. The pod never receives a secret in plain text |
| NetworkPolicy | ingress on the client port from graal-api, the tenant's runs and the pods carrying the store's label; **plus one `from` per declared external client** (namespace AND pod labels); between members, 8432 (a follower relays a write to the leader) and 9433. Egress: DNS, the members, and, if a network embedding provider is declared, its port |
| Certificate | the store's self-signed certificate is set for all engines (Secret `<store>-tls`); Ecphoria only uses it if TLS is enabled (§5) |

The generated keys serve the platform and job bindings (§3). The administration key is never handed to a job.

### 2. Client keys declared by fingerprint

An external client receives its own key. The platform **does not generate it and never sees it**: the client draws it
itself, computes its fingerprint (`printf %s "$KEY" | sha256sum`) and declares it in `options.client_keys`
(`{"name", "role", "sha256"}`). The platform stores the fingerprint as is in `gateway-api-keys`. Why:

- **the platform never holds an external client's secret.** A secret it does not possess does not leak from it, does not
  end up in its vault, its logs or its backups, and its rotation is not its business;
- the fingerprint alone does not allow authentication; its leak only says that a key exists.

Roles accepted at declaration: `reader`, `writer`, `service`, `admin`. Ecphoria also knows `agent`, which the platform
does not offer. A role name unknown to Ecphoria **stops the server at startup**: the platform's validation therefore
refuses it with 400 before any deployment (a typo in a role no longer becomes a write key, it
prevents startup). Only the `service` role (or `admin`) can assert on whose behalf it reads; the other roles, and any SQL
access, only see documents without restriction.

An external client is reached through `options.external_clients` (`{"namespace", "pod_labels"}`): a NetworkPolicy entry
naming the namespace and the pod labels. The labels are **mandatory**: an empty pod selector would open
the whole namespace, validation refuses it and the template never renders one.

### 3. Binding to a job

A connection of type `ecphoria` that designates (`data_store_id`) a store of the **same project** binds to a job (extended
ADR 0109). The **role of the binding is the access mode**:

| Role | Key handed out | Permission required of the job's identity |
|---|---|---|
| `source` | `read-only-api-key` | `/datastore/read` on the store |
| `destination` | `write-api-key` | `/datastore/edit` on the store |

The run receives `<P>_TYPE`, `<P>_ROLE`, `<P>_BASE_URL`, `<P>_TENANT` (always `default`) in clear, `<P>_API_KEY` through
the run Secret (never in clear in the Job) and `<P>_SSLROOTCERT` (a mounted file) **only when the address is https**.
The store of another project does not bind; the other store engines remain refused by a binding.

### 4. What can be modified after creation, and what cannot

| Modifiable (PATCH) | Immutable (400 `DATASTORE_OPTIONS_IMMUTABLE`) |
|---|---|
| `client_keys`, `external_clients` | `embedding` (provider, model, dimension, address), `lexical_profile` |

The embedding provider and the lexical profile determine what is written into the index: changing them would make vectors and
terms already written inconsistent with queries, hence the index invalid. To change them, create another store and
reimport the documents. A PATCH of keys or clients renders the `gateway-api-keys` Secret and the NetworkPolicy again;
the pods **restart once**, through the `graal.systems/keys-checksum` annotation of the pod template, **only if the keys
change**. An identical PATCH touches nothing. The lexical profile is set at creation through
`ECPHORIA_MEMORY__LEXICAL__PROFILE` (`default` or `multilingual`).

### 5. TLS: plain HTTP by default, TLS by explicit operator setting

As of 2026-12-12, Ecphoria serves its REST in **plain HTTP**. By default, the store's address is therefore `http://` and the
boundary is the NetworkPolicy plus the API keys; the bearer token travels in clear **within** the cluster.

The next Ecphoria lot adds TLS to the gateway (`ECPHORIA_GATEWAY__TLS__CERT_PATH`, `ECPHORIA_GATEWAY__TLS__KEY_PATH`).
The platform wires it **behind an operator setting, false by default**: property `graal.datastore.ecphoria.tls`
(`GRAAL_DATASTORE_ECPHORIA_TLS`), chart value `api.datastoreEcphoria.tls`. Disabled, nothing changes. Enabled, for
stores created **afterwards**: the StatefulSet mounts the store's self-signed certificate (the one the platform already sets
for all engines and that graal-api pins), sets the two variables, the probes move to `https`, the recorded address
of the store becomes `https://`, inspection pins that certificate and a job binding receives `<P>_SSLROOTCERT`. It is the
same pattern as Qdrant, OpenSearch, Neo4j and Milvus. A store already created keeps its address (the StatefulSet is not
rendered again); in cluster mode, the peers' REST address moves to https. Raft traffic between peers (port 9433) stays in clear,
within the scope of the NetworkPolicy.

The certificate covers the peers: its DNS names carry `*.<headless service>.<namespace>.svc` (and the
`.svc.cluster.local` form), and peers designate each other by `<store>-<n>.<headless service>.<namespace>.svc`
(`KubernetesDataStoreSchedulerAdapter.dnsNames`, `EcphoriaEngine.START_SCRIPT`). Ecphoria trusts the certificate it
serves itself when no authority is given for its peers: a follower therefore verifies the leader against that
self-signed certificate, without any extra setting.

**The enabled position is proven by template rendering, by inspection against a fake https server with the pinned certificate,
and, on 2026-12-12, by three processes of the engine launched outside a cluster** with the template's environment and startup
script, on a certificate produced by the platform's `SelfSignedCertificate` class: the three nodes ready over https
and verified by their pod name; plain http refused; a write through a follower forwarded to the leader over https; on each
node, reads under principals (a restricted document read by its group, not by another, a document with an empty audience
read by nobody); leader stop, a new leader in 5 s, write and permission change with two nodes then
catch-up of the restarted node; stop and restart of all three with their indexes reread (36 checks out of 36). Gaps between this
trial and a real deployment: no Kubernetes (no probes, NetworkPolicy or volumes), one listening address per
node on the loopback, pod names resolved through a hosts file, the Ecphoria binary built from its
sources and not the pinned image.

## Accepted limits

1. **No default image.** `api.datastoreImages.ecphoria` (`GRAAL_DATASTORE_ECPHORIA_IMAGE`) is empty in the chart: creation
   answers 501 `datastore.ecphoria` and `GET /datastore-engines` says `available: false` until the operator has
   pinned an image by digest. It requires Ecphoria **0.3.1 or later**: 0.3.0 carries the document API, but refuses
   search to a read key, hence to a job bound as `source`. The `memory` variant (neither agents nor model proxy)
   suffices. The server message `graal.datastore.<engine>.image …` is recognized by the console: changing it requires changing
   the console.
2. **No scaling after creation** (501): the composition of the Raft group is set at the first startup of pod 0.
   Scale-down and draining are not supported either.
3. **A single Ecphoria tenant, `default`.** All keys (generated and declared) are bound to this tenant; isolation
   between teams goes through the platform project, one store per boundary to hold, not through several Ecphoria tenants.
4. **Network egress to the embedding provider open by port, without restriction on destination** (review of lot L1): a
   NetworkPolicy cannot designate a Service by its name. A store whose `embedding.url` is on the network can therefore reach
   any destination on that port.
5. **Plain HTTP by default** (§5); enabled TLS is proven by rendering and by three processes outside a cluster, not on a
   cluster or with the pinned image.
6. **The `local` embedding provider does not exist in Ecphoria's published images** (compile option): the
   store starts, reports it in its log and only searches by words. Choose `ollama` or `openai_compatible`.

One more limit: a store created before the `keys-checksum` annotation does not carry it; its first PATCH that does not change the
keys does not add it.

## Options rejected

- **Generating and holding each client's keys**: the platform would hold secrets that are not its own.
- **A TLS termination sidecar**: one more image to admit and pin, while the engine adds its own TLS.
- **One Ecphoria tenant per project**: to be revisited when the engine allows it; meanwhile, one store per boundary.

## Consequences

- Console: the engine is grayed out as long as the image is not pinned, and says why; the options wizard takes the key
  by its fingerprint (a key pasted in clear is refused before sending).
- MCP server: `create_datastore` accepts the engine and its options; `get_datastore` returns the keys by name and role, never
  the fingerprint. No new tool.
- Chart: one more key in `api.datastoreImages`, one `api.datastoreEcphoria.tls` setting; variables in
  `backend/ENV.md`.

## Trial on a cluster (2026-12-13)

On a development Kubernetes, with the published image, a store with one replica then with three (three distinct nodes):
ready in 16 to 36 s; write by a job bound as `destination`; read by a job bound as `source` (documents without
restriction only, write refused with 403); an external client with a service key declared by fingerprint, where each
person only sees their documents; client port closed to a foreign pod; key removed by PATCH, hence restart and 401;
documents still there afterwards; founding pod of the group killed, reads served by a survivor in 1 s, write accepted with two
nodes then read back on the returned pod; deletion with purge. The pipeline of ADR 0127 ran there as a `dlt` job, sources simulated.

A first pass found an Ecphoria 0.3.0 defect, fixed in 0.3.1: search answered 403 to a read key.
Replayed with 0.3.1: all checks pass, 12 out of 12 with one replica and 14 out of 14 with three.

## Not verified

Enabled TLS on a cluster (§5 says what ran outside a cluster); the actual opening of the port to an external client
declared through `external_clients` (only the refusal of a foreign pod is proven); the stop of a whole
server (a pod was killed).
