# ADR 0096 — A single permission model for instantiable data resources: create on the tenant, declare also on the project, own what you create

**Date**: 2026-10-27 · **Status**: proposed (Vincent's request, 2026-10-27, about the `/stream/create` permission:
"it must have a logic and a consistency with the warehouses/lakehouse that can be instantiated in
the app") · **Refines**: [ADR 0028](0028-workspaces-served-by-graal-api.md) §9 (per-resource scope),
[ADR 0071](0071-data-connections-of-a-project.md) (a project's connections),
[ADR 0087](0087-iceberg-catalog-polaris-rather-than-lakekeeper.md) (catalog permissions projected onto Polaris) ·
**Delivered**: branch `feat/droits-ressources-donnees` · **Evidence**: `DataResourceRightsContextTest` (real context,
ordinary tenant), `e2e/resource-permissions.spec.ts`.

## Context

A tenant instantiates or declares five kinds of data resources: **streams** (managed Kafka/Pulsar, or external
stream), **warehouses** (schema of the platform's Trino, or external database), **buckets** (managed on a
bare-metal infrastructure, or existing S3), the **catalog layers** (and, through them, the Iceberg lakehouse served
by Polaris), and a project's **connections**. Workspaces already follow a written rule (ADR 0028).

State measured in the code on 2026-10-27 (`origin/main` @ `83fb87dba`), seeded catalog replayed changelog by
changelog:

| Resource | Create: permission and target | Who holds it (seed) | Read / modify / delete |
|---|---|---|---|
| Stream | `/stream/create` on the tenant (`StreamManager`) | **Tenant Administrator only** (`/*`) | Stream Owner (creator); no tenant role |
| Warehouse | `/datawarehouse/create` on the tenant | Tenant Administrator, **Tenant Privileged** (`/datawarehouse/*`) | DW Owner; Tenant Privileged everything; **Tenant Member reads ALL warehouses** (`/datawarehouse/read` on the tenant) |
| Bucket | **`/bucket/edit`** on the tenant (`BucketManager`): no `/bucket/create` existed | Tenant Administrator only | Bucket Owner; no tenant role |
| Catalog layer | `/catalog/create` on the tenant (`MetaManager`); databases, tables, fields: `/catalog/edit` on the layer | Tenant Administrator, Tenant Privileged (`/catalog/*`) | Catalog Owner; Tenant Privileged everything; Polaris projects the TENANT's `/catalog/read`, `/edit`, `/delete` |
| Connection | `/project/edit` on the project (`DataConnectionManager`) | Project Owner, Project Contributor, Tenant Privileged (`/project/*`) | `/project/read` |
| Workspace | `/workspace/create` on the tenant, `/project/edit` if attached | Tenant Administrator, Tenant Privileged, Tenant Developer | Workspace Owner, or the attached project |

Inconsistencies found:

1. **claire (Tenant Privileged of energie-demo) instantiates a warehouse and a layer, but neither a stream nor a
   bucket**: these two permissions were held by no role other than Tenant Administrator.
2. **Creating a bucket required `/bucket/edit` on the tenant**, that is, the permission to write into ALL the
   tenant's buckets. No role could create without opening everything.
3. **A hidden requirement**: streams, warehouses and buckets seal their credentials in a secret created under
   the CALLER's identity, hence with `/secret/create` on the tenant. A role that had only the permission to create
   the resource was refused in the middle of the creation.
4. **No attachment to a project** for a stream, a warehouse or a bucket: declaring an external resource for one's
   project required a permission on the whole tenant. Only the bucket carried a `graal.systems/project` label (keys of
   low-code), checked by `/project/edit`; the contract did not describe a stream's `labels`.
5. **The console did not guard like the backend**: "New bucket" under `/bucket/edit` (to be fixed with the
   backend), "New layer" under `/catalog/edit` on the tenant whereas the backend requires `/catalog/create`,
   and the database/table/field levels under the tenant whereas the backend checks the LAYER (a Catalog Owner saw
   the button grayed out). The MSW mock gave `/datawarehouse/create` and `/stream/create` to the ordinary member.
6. The register `writes-without-permission.tsv` announced `/stream/create` and `/datawarehouse/create` "on the project":
   the backend checked them on the tenant.
7. **Declaring an external stream came out as 500**: `s_system.stream` required `infrastructure_id`, `options`,
   `username` and `password` (NOT NULL since `job-updates-1.0`), and the repository bound them without `fromOrEmpty` — the
   "external stream without password" treated on 2026-10-19 had never reached the database. Measured by
   `DataResourceRightsContextTest`; fixed here like the trino warehouse (`job-updates-1.2-datawarehouse`) by
   `job-updates-2026-10-27-flux-externe` (relaxed constraints, additive).
8. The MCP server has **no creation tool** for streams, warehouses, buckets or layers (`create_workspace` and
   `create_connection` only): nothing to align, refusals come from the backend.

## Decision

**One vocabulary, one target, one owner** for instantiable data resources
(`r` ∈ `stream`, `datawarehouse`, `bucket`, `catalog`):

1. **Create = `/<r>/create`.** The bucket receives `/bucket/create` (`CommonActions.BUCKET_CREATE`).
2. **Instantiating a MANAGED resource** — deployed stream, schema of the platform's Trino, bucket created on
   the infrastructure, catalog layer (the tenant's lakehouse) — consumes the platform's compute or storage
   and goes through quotas (`streams.max`, `datawarehouses.max`, `buckets.max`): **`/<r>/create` on the
   TENANT, and nothing else**.
3. **Declaring an EXTERNAL resource** — existing stream, external database, existing S3 bucket —: `/<r>/create` on the
   tenant, **or** on the project named by the resource's `graal.systems/project` label. Quotas
   apply likewise (the declaration counts).
4. **Attaching** a resource to a project (setting or changing this label, at creation as on modification) requires
   `/project/edit` on the target project — the rule buckets and secrets already applied, generalized
   (`DataResourceRights`). Removing the label requires nothing beyond the permission on the resource.
5. **The creator becomes owner** (Owner role on the resource: 0020, 0026, 0038, 0047). Reading, using,
   modifying, deleting are then decided **on the resource, by assignment** (Owner, Contributor, Reader), or
   by a tenant role. Attachment does NOT give read access to the project members: the owner shares
   through `/<r>/grant`, as for a secret.
6. **No `/<r>/use` for a data resource.** Using a warehouse is reading its data (SQL query
   under `/datawarehouse/read`); using a bucket in a run is reading it or writing into it (`/bucket/read`,
   `/bucket/edit` on the job identity, `LowCodeS3Credentials`). A use permission without read would make no sense
   here; `/identity/use` remains specific to identities (acting AS them without reading them).
7. **Companion secrets** (password of a stream or a database, keys of a bucket) are created **by the platform**
   (`SystemAuthentications.runAsSystem`), as they were already deleted with their bucket: the permission to create the
   resource is enough. They remain counted by `secrets.max` and can only be read with a permission on them.

8. **A stream carries an identity** (`identity_id`, mandatory column): creating or changing it always requires
   `/identity/use` on it (`IdentityUse`, review of 2026-10-02), as for a job. A Data Engineer or a Project
   Owner therefore also receives the Identity User role (`0051`) on the identity they will have their streams carry; the
   Tenant Privileged already has it (`/identity/*`). Measured by `DataResourceRightsContextTest`: without identity, the
   insert is refused by the database.

Seeded roles (`iam-updates-1.9-ressources-donnees`, context `graal`, additive):

| Role | Added |
|---|---|
| **Data Engineer** (new, `0000-0000-0000-0052`) | `/stream/create`, `/datawarehouse/create`, `/bucket/create`, `/catalog/create` — instantiate and declare, without reading others' resources |
| Tenant Privileged | `/stream/*`, `/bucket/*` — as it already has `/datawarehouse/*` and `/catalog/*` |
| Project Owner, Project Contributor | `/stream/create`, `/datawarehouse/create`, `/bucket/create` — effective for an external resource attached to THEIR project |

**Lossless migration**: each role (shipped or created by a tenant) that carries exactly `/bucket/edit` receives
`/bucket/create`; an assignment of that role on the tenant therefore keeps creation (changeset
`update-1.9-bucket-create-depuis-bucket-edit`, idempotent). No assignment is modified or removed.

Resource × action × role table, **after** (✓ = granted; "project" = on an external resource attached to a
project of which they are Owner/Contributor; "own" = the one they created):

| Resource | Action | Tenant Admin | Tenant Privileged | Data Engineer | Tenant Developer | Tenant Member | Project Owner / Contributor |
|---|---|---|---|---|---|---|---|
| Stream | create managed | ✓ | ✓ (before: ✗) | ✓ | ✗ | ✗ | ✗ |
| Stream | declare external | ✓ | ✓ (before: ✗) | ✓ | ✗ | ✗ | project (before: ✗) |
| Stream | read / modify / delete | ✓ | ✓ (before: ✗) | own | ✗ (unless shared) | ✗ | own |
| Warehouse | create managed (Trino) | ✓ | ✓ | ✓ | ✗ | ✗ | ✗ |
| Warehouse | declare external | ✓ | ✓ | ✓ | ✗ | ✗ | project (before: ✗) |
| Warehouse | read (query) | ✓ | ✓ | own | ✗ | **✓ all** (unchanged) | own |
| Bucket | create managed | ✓ | ✓ (before: ✗) | ✓ | ✗ | ✗ | ✗ |
| Bucket | declare existing S3 | ✓ | ✓ (before: ✗) | ✓ | ✗ | ✗ | project (before: ✗) |
| Bucket | read / write / delete | ✓ | ✓ (before: ✗) | own | ✗ | ✗ | own |
| Catalog layer | create | ✓ | ✓ | ✓ | ✗ | ✗ | ✗ |
| Layer | databases, tables, fields | ✓ | ✓ | own | ✗ | ✗ | ✗ |
| Connection | create / test | ✓ | ✓ | ✗ | ✗ | ✗ | ✓ (unchanged, `/project/edit`) |
| Workspace | create | ✓ | ✓ | ✗ | ✓ | ✗ | ✗ (unchanged, ADR 0028) |

## Consequences

- claire (Tenant Privileged) creates streams and buckets as soon as the migration has run, without any action on their assignment.
- A tenant administrator can entrust the instantiation of data resources to a **Data Engineer**
  without opening others' data or the tenant's secrets to them.
- A developer declares the external database or stream of THEIR project without a permission on the tenant.
- The console guards each creation button with the backend's permission and target (`Can`); the ordinary member of the
  mock no longer has any `/<r>/create`.
- The contract is **additive**: descriptions of the permissions on `createStream`, `createDataWarehouse`, `createBucket`,
  `createLayer`, and `labels` of the `Stream` schema (which the API already accepted and returned).
- **Decided by Vincent on 2026-10-28: the Tenant Member KEEPS read (and query) access to ALL the tenant's
  warehouses** (`/datawarehouse/read` on the tenant, `iam-updates-0.9`), although catalog read access was
  removed from them on 2026-10-02: nothing changes in the permissions. Tightening it would again be a decision (loss of permission).
- **Gaps left open**: the console
  does not yet offer attaching a stream to a project (the label is set through the API and through the labels of the
  warehouse and bucket forms); a `Can` set on a link ("New …") does not visually gray out the
  link (known pitfall of the pattern, `apps/console/CLAUDE.md`).

## What would change our mind

- A need to attach READ access to the project (all members of a project read its resources, as for a
  workspace): that would need an assignment per project, not a label, so that removing a member
  cuts off read access.
- A per-project quota of data resources: the "project" target of creation would then also serve the
  count.
- A use of a resource without reading its data (a stream a job publishes to without being able to consume it): we
  would then introduce `/<r>/use` on the model of `/identity/use`.
