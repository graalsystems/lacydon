# ADR 0088 — A Kubernetes infrastructure is declared by kubeconfig, in the chosen namespace; a tenant's cluster is "untrusted"

**Date**: 2026-10-24 · **Status**: **accepted** (Vincent's request, 2026-10-24: "users
(admin) must be able to add a kubeconfig to use another k8s cluster or the same one, according to their rights on
that cluster, and choose a namespace") · **Amends**: R0.4 / SEC-2 (kubeconfig written by the platform admin only) ·
**Refines**: [ADR 0025](0025-one-secret-per-run-owned-by-its-job.md) (secrets to a cluster controlled by the
tenant) · **Delivered**: graal#278 · **Evidence**: `dev/smoke/infra-kubeconfig-demo.sh` on dev.

## Context

graal launched all workloads in a global namespace (`graal.run.namespace`, `graal-run`) of the platform's
cluster. An infrastructure could carry a kubeconfig (sealed, never returned), but only the platform admin
wrote it (R0.4, review RT-02: escalation through the kubeconfig of a shared infrastructure), the `context` was ignored,
no check said what rights it gave, and the console exposed nothing.

## Decision

1. **Namespace per infrastructure.** `KubernetesTarget.namespace` (DNS-1123, ≤ 63): empty = `graal.run.namespace`.
   Runs, YARN, distributed Spark, logs, cleanup, watcher, measurements, capacity, workspaces, endpoints, streams and warehouses
   take the target's namespace. The kubeconfig's `context` is honored.
2. **Rights are verified, not assumed.** `POST /infrastructures/{id}/check` sends `SelfSubjectAccessReview`s
   in the effective namespace (rights of the reference Role `graal-scheduler`, existence of the runs' ServiceAccount) and
   returns `{namespace, server, checks[], ready}`. The same verification is replayed at creation and on PATCH: 400
   `KUBECONFIG_INSUFFICIENT_RIGHTS` or `KUBECONFIG_UNREACHABLE` (fixed reasons); `?skip_check=true` reserved to the platform
   admin. graal only ever acts with the rights of the kubeconfig.
3. **Who writes a kubeconfig.** The platform admin, always. A **tenant admin**, on an infrastructure
   **private** to their tenant only, if the apiserver is public (destination policy, ADR 0070) or in
   `graal.infrastructures.kubeconfig.allowed-servers` (`KubeconfigServerPolicy`; dev: `https://kubernetes.default.svc`).
   A shared infrastructure remains with the platform admin (RT-02).
4. **A tenant's cluster is UNTRUSTED** (`Infrastructure.trusted`, persistent, set by the server only) as soon as
   a non-platform-admin writes kubeconfig, namespace, context or mode; it only becomes trusted again if the
   platform itself provides the kubeconfig (or an in-cluster mode). On an untrusted cluster, as on a device
   (ADR 0025): **no secret** goes there — job identity, RGW/S3 keys (including hadoop datalake, now through
   `secretKeyRef`), registry, passwords, internal addresses; a job that needs them is refused
   (`INFRASTRUCTURE_NOT_TRUSTED`); workspaces, endpoints, streams and warehouses are refused
   (`INFRASTRUCTURE_WORKLOAD_UNSUPPORTED`).
   **Amended by [ADR 0114](0114-kerberos-the-customer-kdc-or-one-managed-kdc-per-customer.md), point 4 (lot K3,
   2026-11-25)**, in this direction only: a `cluster-secret` Kerberos identity designates a `Secret` of the
   infrastructure's namespace (keytab, or Hadoop delegation tokens), which graal never reads — the kubelet mounts it in a
   platform container. Nothing LEAVES graal: it passes to an untrusted infrastructure, on that
   infrastructure only. A keytab from the vault, an account password or the keytab of the managed KDC remain refused
   (`INFRASTRUCTURE_NOT_TRUSTED`, before any read). On an untrusted infrastructure, `get secrets` is no longer required
   by the rights verification (point 2): indicative ([guide](../guides/kerberos-keytab-on-premises.md)).
6. **Served workloads in the namespace of a trusted infrastructure** (2026-10-26). Workspace, kernel, endpoint and stream
   are created AND reached in the infrastructure's namespace (`<service>.<namespace>.svc`, `RelayNamespaces`); a
   workspace's namespace is written by graal-api into its signed ticket and then session (HMAC, format unchanged without
   an own namespace). Guards: never an untrusted infrastructure, nor the platform's namespace (`graal`), nor
   `kube-*` (refusal at creation, fallback to `graal.run.namespace` at the relay). The target's cluster must be
   graal-api's, and this is VERIFIED (2026-10-26, `PlatformCluster`): the kubeconfig carries the certificate authority of the
   ServiceAccount of graal-api's pod (in-cluster: yes; graal-api outside a pod: nothing to compare, as before). On
   another cluster, workspace, kernel and endpoint are refused (400 `INFRASTRUCTURE_WORKLOAD_UNSUPPORTED`, "not graal-api's")
   instead of a silent 502; a stream, which only serves the runs of its cluster, remains allowed there. Reaching them on another
   cluster (proxy of the target's apiserver, or exposed ingress) is another workstream. The warehouse is not concerned:
   a managed warehouse is a schema of the platform's Trino, with no infrastructure or deployment (Starburst, the only
   deployment, is cut off with 501). On the paved road, the network must open
   `graal` → that namespace.
5. **Hardening** (three security reviews): IP of an untrusted target's apiserver resolved, checked and pinned for
   each client (DNS rebinding); the watcher only accepts runs launched on the followed infrastructure; the platform's
   kubeconfig is removed on switching to untrusted and outside kubeconfig mode; JSON Patch never reads the
   kubeconfig (`KUBECONFIG_PATCH_REFUSED`); changing only the namespace or context of platform credentials
   requires `KUBECONFIG_REQUIRED`; 409 `INFRASTRUCTURE_TARGET_IN_USE` if served workloads run there.

## Consequences

- A tenant admin plugs in their own cluster (or a namespace of the platform's cluster that the platform opens to
  them, like `graal-demo` on dev) and launches jobs there **without secrets** (bash, python, public Docker…); jobs that
  read the tenant's data stay on a trusted infrastructure.
- A trusted infrastructure in another namespace (set by the platform admin) receives the secrets, and its workspaces,
  endpoints and streams run there (point 6). Proven on dev on 2026-10-26 (graal-api 13f1d63d) on
  "dev · graal-demo (trusted)", namespace `graal-demo`, by `dev/smoke/relais-namespace.sh preuve`: session (6×7 → 42,
  kernel reached by graal-api), Jupyter workspace opened through the proxy (303 + cookie, 302 → /lab), Kafka stream
  `…graal-demo.svc:9092`, MLflow endpoint `running` in 70 s (`proxy/infer` [5.0, 8.0, 32.0], `proxy/metadata` 200), pods
  verified in `graal-demo`, full cleanup. The same proof on `graal-run` (this-cluster) is green.
- **Prod, 2026-10-26** (graal-api 13f1d63d, infrastructure `prod-in-cluster`, `graal-run`): the same proof, green —
  session 6×7 → 42, Jupyter workspace opened through the proxy on `*.ws.graal.systems` (303, 302 → /lab), Kafka stream, MLflow
  endpoint `running` in 89 s (`proxy/infer` [5.0, 8.0, 32.0], `proxy/metadata` 200); temporary project, identity and admin
  account deleted, `graal-run` empty afterwards.
- Proven on dev on 2026-10-24: the admin of tenant `energie-demo` registers the dev cluster through the kubeconfig of
  ServiceAccount `graal-demo-runner` (namespace `graal-demo`); all required rights ✓; a job without identity runs
  in `graal-demo` (pod `Succeeded`, run `complete`); a job with identity is refused (400 `INFRASTRUCTURE_NOT_TRUSTED`).

## Limits (stated as they are)

- Devices keep their behavior (omission rather than refusal; no pinning, their apiserver is an IP literal).
- The same JSON Patch defect (reading a secret field through `copy`) existed elsewhere: audited on 2026-10-25. The
  UNSEALED `secret` of an identity, a device's target and the password of a ticket's contact could be copied to
  `/description`. Fixed for the 40 callers of `JsonUtils.applyPatch`: each value absent from the public view
  is replaced by a sentinel before the patch; a moved or duplicated sentinel is a refusal (400
  `INVALID_PATCH`), a `test` only compares with it. The review showed that a check of the pointers alone could be bypassed
  (`/items/+1`, index shifted by an `add`). Same audit: the response of `PATCH /identities/{id}` was returned without a view,
  secret in clear text (view of reads applied), and `remoteIdentityId` could be rewritten (rotation then targeted the Keycloak
  client of another identity): it now designates the resource. Write-only fields (`password`,
  `client_secret`, `data`) were not exposed; webhook secrets are not in the job's JSON.
- Same audit: `GET /history` returned the entity read from the repository, without permission or view, for any identifier set by
  `POST /history` (IDOR within the tenant). It now follows the global search rule (ADR 0043): summary,
  re-read under the read permission of its type, removed otherwise; `POST` refuses a type that history does not render, the
  read is bounded to 50 entries.
- Real run on a cluster OTHER than graal's: proven on 2026-10-25 on a "third-party" k3d cluster
  (`dev/smoke/infra-kubeconfig-k3d.sh all`) — kubeconfig of an account of namespace `team-data`, allow list
  reduced to this apiserver, rights verified (ready), bash job without identity `complete` (pod `Succeeded`, no secret
  mounted), job with identity refused (400 `INFRASTRUCTURE_NOT_TRUSTED`). Not yet on an external cluster reached over
  the network (off the workstation).

## What would change our mind

- A need for data on a tenant's cluster: temporary credentials bounded to the project (STS) rather than the
  tenant's keys, which would remain withheld.
