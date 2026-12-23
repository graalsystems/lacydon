# ADR 0021 — The open decisions of the three design documents, decided

**Date**: 2026-09-28 · **Status**: accepted · **Scope**: `run-orchestrator.md` (§0.2, §0.4),
`sas-port.md` (§9) and `yarn-bridge.md` (§9)

## Context

The three design documents merged on 28/09 (#6, #7, #9) describe how to "finish everything"
(review of 27/09, decision 1). They left open decisions without which
no lot of wave 3 can start. Vincent decided four of them on 28/09. For the others, they asked
to move forward ("do what needs to be done"): they follow the document's recommendation, and they remain open to revision
by a new record.

## Decision

### 1. Decided by Vincent on 28/09

| # | Question | Decision |
|---|---|---|
| D-O1 | Access of runs (Spark, PyIceberg) to the Iceberg catalog | An **Iceberg REST facade in graal-api**, on top of the JDBC catalog. Only graal-api and Trino read PostgreSQL; a run never reaches `graal:5432`. **Amends [ADR 0020](0020-iceberg-jdbc-catalog.md) §2** (amendment A-3) |
| D-O4 | Tenants' private images (type `docker`, custom runtime, private registry) | A **pull secret set up by the platform** in `graal-run`, never read, created or modified by graal-api. The template references it by name (`imagePullSecrets`), and this reference is configurable in the chart. **Exception to rule 9** of `backend/CLAUDE.md`: it must be written there, after the POM merge (C8), which rewrites that file |
| D-O9 | Scope of the S3 credentials handed to a run | **RGW STS, spike first.** Spike S-3 checks on a test RGW that session policies are accepted. Enabling STS on the Ceph of `data` is then an **action for Vincent**, with a written procedure: `data-svr1` is the platform's single point of failure. Until then, the fallback (the tenant's keys) is **displayed** in the console and in the documentation |
| SAS 1 | JVM of the SAS runtime | **JRE 21 in all SAS images** (`sas`, `sas-spark`), bytecode 17. graal-api stays on Java 25. If spike K6 proves Beam 2.76 and `beam-runners-spark-4` on JDK 25, we switch over |

### 2. Document recommendation adopted by default

**Orchestrator** (`run-orchestrator.md` §0.2):

| # | Decision |
|---|---|
| D-O2 | Run token: a JWT in an environment variable for a bounded unit; a **projected** ServiceAccount token (audience `graal-api`, 1 h) for a long unit |
| D-O3 | `hive` = HiveQL executed by **Spark SQL** on the Iceberg catalog (amendment A-4) |
| D-O5 | MXNet shipped behind a flag, frozen image, with a warning (project in the Attic) |
| D-O6 | `spring-cloud-data-flow`: Task and Stream applications run **without an SCDF server** |
| D-O7 | Durable streams only with a StorageClass whose CSI secrets live outside `graal-run` (infra PR); otherwise, not durable, and that is displayed |
| D-O8 | No PyPI or Maven mirror in v1: only wheels and jars uploaded as libraries can be installed |
| D-O10 | Seed revised (`job.cpu.max` 16, `job.memory.max` 32 Gi) and quota exemption for `graal-run` on dev (infra PR 8) |
| D-O11 | Workspace type `livecoding` removed (400) |
| D-O12 | No more warehouse materialization in `graal-run`: a warehouse becomes a catalog of the chart's Trino |
| D-O13 | Custom runtime: a **referenced image** in v1 (lot L-C11); building from a Dockerfile by graal's CI only if the platform accepts it (L-C12), otherwise an accepted 501 |
| D-O14 | YARN bridge: internal `ClusterIP` by default, NGINX TransportServer **reached through the operator's VPN only** for an external client, **never public** without a new decision; token only in v1, Kerberos in lot 6 |

Amendments **A-1 to A-9** (§0.4) are accepted. They amend ADR 0018, 0019 and 0020 where those records
contradict them; in case of discrepancy, the design document is authoritative.

**SAS port** (`sas-port.md` §9):
- **Grammar**: clean rewrite, without reusing the `.g4` files of uncertain origin.
- **Procedures**:
  - TABULATE and OPTIONS move to v1.1;
  - SGPLOT and SGSCATTER, which require a rendering engine, are to be finished after v1;
  - S3, CAS, SETINIT and PRODUCT_STATUS will **never** be ported, because they imitate a Viya server or SAS license management (legal risk).
- **Name of the workspace**: "SAS program editor", and not "SAS Studio", which is a trademark.
- **Conformance corpus C** (20 programs and their outputs produced under license): **action for Vincent**, with a pilot customer. Without it, no sales argument is allowed.

**YARN bridge** (`yarn-bridge.md` §9): the recommendations for Q1 to Q12 are adopted.

| Question | Decision |
|---|---|
| Q1 | Operator's VPN only |
| Q2 | Token in v1 |
| Q3 | `yarn-bridge/` is a Maven project at the root, outside the backend reactor |
| Q4 | The queue is `<project>` by default |
| Q5 | Permissions of the S3 credential: the document's recommendation |
| Q6 | Separate internal contract, not generated in `web/packages/api` |
| Q7 | Deviations from ADR 0018 and the ADR 0019 line accepted |
| Q8 | `sqoop` through a Spark JDBC facade |
| Q9 | `hive` through Spark SQL |
| Q10 | Short type names |
| Q11 | The k3d test bench mirrors the platform's baseline, quota and LimitRange |
| Q12 | `PATCH /bridges/{id}` → 501 right away |

## Consequences

- Wave 3 can start as soon as the POMs are merged (C8). The order of the lots is that of the documents.
- **Actions for Vincent** arising from this record:
  - enable STS on the RGW of `data`, after spike S-3;
  - provide SAS corpus C;
  - decide on any public exposure of the bridge.
- The platform pull secret (D-O4) becomes a change on the host platform side (for `graal-run`), to be passed on its own, gate first.

## What would change our mind

- A failed spike: S-3 for STS, K6 for the SAS JVM 25, the Iceberg REST facade prototype (beyond 20 days).
- A pilot customer who imposes Kerberos, or public exposure of the bridge.
