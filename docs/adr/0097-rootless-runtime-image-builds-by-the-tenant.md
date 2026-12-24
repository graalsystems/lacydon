# ADR 0097 — A tenant builds its runtime images without root: a platform base plus a layer of pip packages, assembled by crane

**Date**: 2026-10-27 · **Status**: **accepted** (Vincent's decision, 2026-10-27: "open runtime image building
to the tenant"; constraints set: PSA `restricted`, no cluster-scoped object, no Secret or Role
created by the chart, Harbor images by digest, signature if the chain allows it) · **Reopens**: debt 53 of
`backend/CLAUDE.md` (settled on 2026-10-03 by cutting the kaniko path) · **Refines**: [ADR 0016](0016-runtime-image-resolution.md),
[ADR 0019](0019-one-networkpolicy-per-run.md), [ADR 0025](0025-one-secret-per-run-owned-by-its-job.md),
[ADR 0083](0083-operating-a-customer-pipeline-in-graal-run.md) · **Scope**: `backend/app` (runtime domain,
scheduler, `runtime-build*.ftl` templates), `runtime-images/image-builder`, `deploy/graal`, `web/apps/console`
(Runtimes area), infra (Harbor project `graal-builds`)

## Context

Since the legacy, the contract has carried the routes of an "own" runtime: `POST /runtimes`, its versions and their
dependencies, `PATCH /runtimes/{id}/builds` (launch a build), the status and log of a build.
The legacy served them with **kaniko** (`gcr.io/kaniko-project/executor:debug`) and an `ubuntu:xenial` init, the
tenant's Dockerfile as input, registry credentials on the command line — and did not even create the Job
it rendered. Debt 53 cut it to 501 on 2026-10-03; the console showed the RT-22 note ("no build Job
created, kaniko root").

Customers nevertheless need to add their libraries to the platform images (a `pip install` at the start
of each run costs time and opens each run's egress to an index). The constraint is that of `graal-run`:
**namespace shared by all customers, PSA `restricted`, no Secret other than the run's**, no
cluster-scoped object, no user namespaces required of clusters.

## The options

| Method | What it requires | Verdict |
|---|---|---|
| **kaniko** (the legacy) | root in the container (it unpacks the base image onto `/` and runs the `RUN` there); the project is archived by Google (2025) | **refused**: PSA `restricted` forbids `runAsUser: 0`, and the customer's Dockerfile runs as root |
| **BuildKit rootless** (`moby/buildkit:rootless`) | user namespaces + `seccompProfile: Unconfined` and `appArmorProfile: Unconfined` (mounts in the container) — or `--oci-worker-no-process-sandbox`, which removes the isolation of `RUN`s | **refused**: PSA `restricted` requires `RuntimeDefault`/`Localhost`; "no user namespaces required" |
| **Buildah / Podman** rootless | `/dev/fuse` or `SETUID`/`SETGID` (newuidmap), user namespaces | **refused**: capabilities and device outside `restricted` |
| **Jib-core** (Java, in graal-api) | graal-api assembles and pushes itself; the layer must reach it (bucket or stream) | **set aside for v1**: graal-api would hold the push credential AND the transit of the archive; one more transfer |
| **Platform base + package layer, assembled by `crane`** | no daemon, no mount, no privilege: go-containerregistry reads and writes the registry over HTTP | **retained** |

## Decision

1. **No Dockerfile.** A tenant runtime = a **base** (a logical NAME from the image table,
   `graal.runtime.build.bases`, `python` by default — never a free image reference) + **versions**, each
   a list of **pinned pip packages** (`name==version`, exact version, 1 to 200, without option, URL or duplicate:
   `RuntimeBuilds.validate`). Another list is another version. `apt` does not exist (it would require root); conda and
   R: later, same model.
2. **The build Job** (`runtime-build.yaml.ftl`), PSA `restricted` from end to end (`runAsNonRoot`,
   `drop: [ALL]`, `seccompProfile: RuntimeDefault`, `allowPrivilegeEscalation: false`, `readOnlyRootFilesystem`,
   SA `graal-runner` without a mounted token), two containers whose **separation is the security**:
   - `install` (init) runs in **the base image itself** (same interpreter, same ABI as the jobs):
     `pip install --user --only-binary=:all:` with `PYTHONUSERBASE=/layer/root<image's user site>`, then
     `pip check`. Wheels only: **no `setup.py` is executed** at installation. Neither Secret nor token;
   - `<key>-driver` is the platform's tool, `runtime-images/image-builder` (the toolbox + the `crane` binary
     from its official image pinned by digest). It **recomputes** the path to archive from the base's
     configuration (`PYTHONUSERBASE`, otherwise `$HOME/.local`) — never from what the installation wrote —, makes ONE
     tar layer of it, `crane append` on the base, `crane mutate` for the provenance labels
     (`org.opencontainers.image.base.{name,digest}`, `systems.graal.{tenant,runtime,runtime-version,build}`), pushes,
     and publishes the digest through the `GRAAL_RUN_RESULTS` line of its log (`RunResults` mechanism).
3. **A build is a run** of the runtime's build job (one `runtime` job per runtime, in the project
   chosen at creation, `max_retries` 0, `graal.runtime.build.timeout-seconds`): quotas, run NetworkPolicy, Job
   suspended until its Secrets exist, event tracking, log (including the archive), cleanup — the whole path of a
   run, nothing parallel. This job is neither created nor launched by `POST /jobs` or `POST /jobs/{id}/runs` (400
   `JOB_INVALID`): only `RuntimeManager` does it, under a Reactor context marker that no HTTP client can
   set. The specification (resolved base, target repository, requirements) is frozen in `run.metadata.runtime_build`
   (and protected from a `PATCH` of the run, like the low-code definition); the scheduler **cross-checks** it before any rendering.
4. **The push credential is not a new Secret.** It is a sealed secret **of the tenant** (ADR 0015),
   designated by the metadata `runtime-build-secret-id` that only the platform administrator writes, in the format
   of the pull secret of ADR 0083 (`{"server","username","password"}`, `server` = registry of the target). graal-api
   puts it into **the run's Secret** (`<key>-run-credentials`, ADR 0025: owned by the Job, deleted with it)
   under the key `GRAAL_REGISTRY_AUTH`, mounted as `config.json` (mode 0440, pod group) in the **only** push
   container. The installation container does not mount it (`TemplateComplianceTest`). Never to an
   untrusted infrastructure or a device (400 `INFRASTRUCTURE_NOT_TRUSTED`).
5. **The destination never comes from the caller**: `<runtime-build-repository>/runtime-<runtime id>:<run
   id>`, `runtime-build-repository` being a tenant metadata set by the platform administrator
   (at the operator's, `registry.example.com/graal-builds/<tenant>`). At the end, the platform recomputes the
   repository from the tenant and only accepts from the log the digest (`sha256:` + 64 hex digits): the version receives
   `image = <repository>@sha256:…` and `build_id`. A job uses it through `options.docker_image`; it pulls it through the
   existing mechanism (`<key>-pull` from `registry-secret-id`, allowlist `runtime-allowed-registries`).
6. **The egress of the build run**: the registry (base and target) and the index, nothing else — through the
   run's CiliumNetworkPolicy (exact `toFQDNs`, 443) on a Cilium cluster, through `/32`s resolved at launch
   elsewhere. The index is **the platform's** (`graal.runtime.build.pip-index-url`; at the operator's, an
   Artifact Keeper cache), never PyPI directly: empty = 501.
7. **Permissions**: a tenant runtime (`scope: tenant`, `tenant_id` in the database) is only seen by it; it is written,
   versioned and built by its administrator (`/tenant/admin`). The catalog (`scope: platform`) remains written
   by the platform administrator and built by CI (`runtime-images/`): `PATCH …/builds` answers 400 there.
8. **Feature off = 501 `feature_disabled`**: `runtime-build` without repository or credential for this tenant, or
   without index; `runtime-image/image-builder` without a configured tool (`GRAAL_RUNTIME_IMAGE_IMAGE_BUILDER`, empty by
   default); `runtime-image/<base>` without a base image.
9. **Contract, additive**: `Runtime.{project_id, base, scope}`, `RuntimeVersion.{dependencies, image, build_id}`,
   query parameters `version_id` and `infrastructure_id` of `PATCH /runtimes/{id}/builds`. No new
   operation.

## Consequences

- Debt 53 is reopened and delivered for pip; the kaniko path remains removed (`RuntimeBuildRemovedTest`).
- `graal-run` receives no new Secret: the `GRAAL_REGISTRY_AUTH` key lives in the existing run Secret.
  The exception to rule 9 of `backend/CLAUDE.md` grows by one line: the push container of a
  build reads the tenant's push credential.
- **Residual risk, written down**: a single Harbor project `graal-builds` and a single robot `graal-builder` for all
  tenants (Harbor does not restrict a robot to a sub-path): isolation between tenants rests on
  graal-api computing the destination and on the credential being mounted only in a container that executes
  no tenant code. The push container READS files produced by the tenant's code (tar archive
  by BusyBox, then crane): a flaw in these readers would be the attack path. Per-tenant Harbor projects
  would close this risk at the price of one infra PR per customer.
- A `.pth` of an installed package runs at Python startup: in `install` (`pip check`), it is the tenant's
  code in a container without a secret; in jobs, it is the image they asked for.
- Pushed images remain in the registry after the runtime is deleted (Harbor retention `runtime-builds`:
  last 3 per repository + everything pulled in the last 30 days; 50 GiB quota).

## What remains (and is NOT done by this decision)

- **Signature**: the images produced are **not** signed. The CI's cosign key cannot enter
  `graal-run` (tenant code); signing them from graal-api would require a platform signing key in
  Infisical and writing the signature to the registry with the push credential — to be decided (Vincent). The
  provenance labels and the pinned digest are set.
- conda and R (same model: platform base + layer); a `jupyter` or `python-ml` base.
- The `graal-builder` robot must be able to READ the public base `graal-runtime` with its credential (crane only
  presents one per host) — to be checked on Harbor.
- Prod: not opened (index, image-builder and tenant metadata set on dev only).

## What would change our mind

- A target cluster that grants user namespaces to pods (`hostUsers: false` generalized) would make BuildKit
  rootless admissible, and with it Dockerfiles; the question would again be "do we want to run a
  customer's Dockerfile", not "can we".
- Customers who require system packages (apt): that would need richer bases on the platform side, not
  root on the customer side.
- An isolation incident between tenants in `graal-builds`: move to one Harbor project per tenant.
