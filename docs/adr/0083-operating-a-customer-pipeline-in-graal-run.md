# ADR 0083 — A customer pipeline runs in `graal-run` with its image, its declared destinations, and operations that survive the pod

**Date**: 2026-10-20 · **Status**: proposed (to be validated by Vincent: it **replaces D-O4** of
[ADR 0021](0021-design-decisions-of-09-27.md), which Vincent had decided on 28/09) · **Scope**:
`backend/app` (k8s scheduler, `RunNetworkPolicies`, `RuntimeImageResolver`, `ImageRegistryAllowlist`,
`WorkflowEngine`, `RunResults`, logs, notifications), console, MCP, the operator's infrastructure (`graal-run`
baseline policy, `graal-runtime/templates/runtime-rbac.yaml`, Kyverno, AppProject `tenant-graal`)

## Context

On 2026-10-20, Vincent asks to run a group project on graal (step P2 of
`strategy/plan-2026-10.md`), "the cleanest and most lasting
solution", "compatible with the usage of several customers". The candidate, client360 (dlt + dbt +
Postgres RLS, in prod), cannot come today (measured on 2026-10-20):

- `graal-run` only pulls from the **public** Harbor project `graal-runtime`: no pull secret, and D-O4
  (a secret set by the platform) was rejected on the infra side (`values-graal-run-*.yaml`, "never a
  customer image");
- a run's egress is only opened for low-code jobs, as /32s resolved at launch
  (`LowCodeEgress`), which does not hold up against SaaS APIs behind a CDN (Graph, Google, LinkedIn);
- logs disappear one hour after the run ends (`ttlSecondsAfterFinished: 3600`);
- workflows have no concurrency policy, no "always" step, no parameters passed to
  jobs, and no lateness alert.

## Decision

1. **Private images: one read-only Harbor robot per customer project, materialized per run.**
   The credential is a tenant secret of type `registry` (sealed, ADR 0015). At launch, graal-api
   creates `<run-key>-pull` (`kubernetes.io/dockerconfigjson`, ownerReference the Job, hence deleted
   with it). The allowed image prefixes form a **per-tenant allowlist** (set by the platform
   admin), checked **when the job is written** (400) **and at launch**, on top of the global
   allowlist and Kyverno `only-harbor-images`. Kyverno requires that a `graal-run` pod only cite in
   `imagePullSecrets` the `<run-key>-pull` of **its** `graal.systems/run-id`. The old
   `<id>-s` and `${key}-docker` disappear. **Replaces D-O4**: graal-api already has `get secrets`
   on all of `graal-run`, a secret set by the platform would not be hidden from it, and one infra PR
   per customer does not scale to N customers. Amends rule 9 of `backend/CLAUDE.md` (third
   exception: `<run-key>-pull`).
2. **A run's destinations are those its project declares, for every job type.**
   Generalization of [ADR 0071](0071-data-connections-of-a-project.md) §4 beyond low-code:
   a job references connections; the run's NetworkPolicy (ADR 0019) opens them. An
   `http` connection opens its FQDNs through a `CiliumNetworkPolicy` **of the run**: `endpointSelector` on
   `graal.systems/run-id`, `toFQDNs` as **exact** `matchName` (no `matchPattern`, no `*`),
   port 443/TCP only, and the L7 DNS rule to kube-dns that makes `toFQDNs` effective. graal-api never
   sets `toEntities`, `toCIDR`, `toCIDRSet` or an ingress rule. A connection to
   `<svc>.<ns>.svc` opens a `namespaceSelector` + port, and **the destination tenant consents** through
   its own ingress half. **Without Cilium, an `http` connection answers 501 `feature_disabled`
   (`run-egress/fqdn`)**: no fallback to /32, which does not hold up in front of a CDN and would open IPs
   shared with other customers of the CDN.
3. **The labels that carry security are set by graal alone.** Delivered (lot L0, 2026-10-21):
   a `metadata.labels` key with the same name as a platform label (`tenant_id`, `run_id`…,
   prefixes `graal.systems/`, `kubernetes.io/`, `k8s.io/`, case-insensitive) is
   refused with 400; every key and value of `labels`, `affinity` and `toleration` must be a
   valid Kubernetes label (no newline, no object); the templates filter and quote the
   lines written before (`labels.ftl`). `affinity` and `toleration` keep the reserved prefixes:
   a `nodeSelector` on `graal.systems/pool` is an intended placement. Network selectors and
   Kyverno rely on `graal.systems/run-id`; `RunEventWatcher` and `ResourceUsageSampler`
   read the labels set by graal, never the user's. `graal.systems/tenant` and
   `graal.systems/project` arrive with lot L1 (network).
4. **Operations survive the pod.** At the end of the run, graal-api keeps **in the database** the end of the
   log (1 MiB per run at most, the beginning truncated and flagged) and the declared **run report**:
   a PLATFORM format (`RunReport`: invocations, then per step a normalized outcome
   `success`/`failure`/`warning`/`skipped`/`unknown`, duration, rows, message, dependencies), which a
   run emits through a `GRAAL_RUN_REPORT {…}` line of its log — any runtime, custom image
   included. No notion of tool enters the API: only the dbt template translates
   `run_results.json`, `sources.json` and `manifest.json` into this format; another tool (dlt, a
   script) does the same without touching graal-api. Served by `GET …/runs/{run_id}/logs` and
   `GET …/runs/{run_id}/report` (200 with empty lists without a report); purge after 30 days. The tenant's bucket is not used in v1: the database is enough at this volume, and the purge
   and permissions stay in a single place.
5. **Workflows carry the semantics of a production scheduler**: maximum number of active
   runs per workflow (409 `workflow_concurrency`), per-step trigger rule
   (`all_success`, `all_done`, `one_failed`), run parameters passed to jobs
   (`GRAAL_WORKFLOW_PARAMETERS`), resume from the failed step (`rerun`), per-step timeout;
   lateness and slowness alerts. Named locks across workflows are postponed (v1.1).
6. Any change to the REST contract is **additive** (rule 2), with regeneration of the front client.

## Consequences

- operator's infrastructure: **first** the Kyverno policies that bound
  the `graal-run` CNPs (mandatory `graal.systems/run-id` selector, `matchName` without wildcard, neither
  `toEntities`, nor `toCIDR`, nor ingress) and a pod's `imagePullSecrets`, **then** graal-api's
  `cilium.io/ciliumnetworkpolicies` RBAC in `graal-run`; `CiliumNetworkPolicy` on the deny
  list of AppProject `tenant-graal`; an ingress half in the baseline policy of each destination
  tenant. These policies cannot be proven on k3d (no Cilium): the proof is on
  the dev cluster.
- graal-api holds in memory, for the duration of a launch, a tenant's registry credential:
  same exposure as low-code secrets today.
- Retained logs may contain personal data: they inherit the
  `/project/read` permissions and the database encryption; the purge is at 30 days.
- The `ResourceQuota` of `graal-run` (6 CPU, 16 Gi) is shared: no per-tenant cap
  prevents a single customer from consuming it. To be handled before a second customer.
- The first customer (client360) must amend its DPIA before prod: its processing moves into a
  shared namespace. Its shadow mode writes to a schema distinct from its prod marts.

## Addendum 2026-11-02: DNS lives only in the CiliumNetworkPolicy

Measured on dev (run 85c946ab, tenant energie-demo, `http` connection to api.github.com): `example.org` and
`kubernetes.io` resolved from a run while TCP to these destinations was refused. DNS was an
exfiltration channel: the NetworkPolicy opened 53 UDP/TCP to kube-dns without L7, and Cilium takes the **union** with the
CNP's L7 `matchName` rule.

- **Disarmed by default**: new flag `graal.run.network-policy.dns-restricted`
  (`GRAAL_RUN_NETWORK_POLICY_DNS_RESTRICTED`, chart `api.runNetworkPolicyDnsRestricted`), false. Flag false: rendering
  strictly as before (53 in the NetworkPolicy, CNP only with FQDNs, CNP DNS rule unchanged).
  **The measured finding (DNS open) remains OPEN as long as it is not armed.**
- Armed (with the Cilium flag), the run's NetworkPolicy opens **no** 53; DNS goes entirely through the CNP.
- **Every** run then has its CNP (same cycle: bootstrap, Job, owned, deletion of the bootstrap), with or
  without FQDNs; without FQDNs, no `toFQDNs` rule.
- **PREREQUISITE before arming** (infra change, cluster-wide): Cilium `tofqdns-dns-reject-response-code: nameError`.
  Measured on dev and prod (Cilium v1.16.4, current value `refused`): a pod's resolv.conf = `search <ns>.svc.cluster.local
  svc.cluster.local cluster.local …`, `ndots:5`. With glibc (`__res_context_search`), a REFUSED response gives
  `TRY_AGAIN` with an rcode other than SERVFAIL, so the search list **stops**: `login.microsoftonline.com` (fewer than
  5 dots) is first queried as `….graal-run.svc.cluster.local`, which neither a `matchName` nor `*.<ns>.svc…` (a single
  label, no `**` in 1.16) allows: REFUSED, `getaddrinfo` returns EAI_AGAIN, the run breaks (same for a cluster
  name with fewer than 5 dots). With `nameError` (NXDOMAIN), glibc continues through the search list to the absolute name.
- DNS allow list of the CNP: exact `matchName` per FQDN, plus `matchPattern` `*.<ns>.svc.<domain>` and
  `*.*.<ns>.svc.<domain>` for the run's namespace, the platform's and those of the connection targets.
  The domain comes from `graal.run.network-policy.cluster-domain` (default `cluster.local`); `dns-extra-patterns`
  adds patterns (e.g. an S3 addressed by name); `*` alone and a leading `**` are refused at startup.
- Residuals: the DNS rules of managed warehouses/databases (`dwh.network-policies`); a possible
  `matchPattern "*"` rule of the host platform that would target run pods (not verified); the semantics of `*` (a
  single label) to be confirmed on the Cilium version of dev.

## What would change our mind

- A customer who refuses a shared namespace: we build a **remote executor** (runs in the
  customer's namespace or cluster, orchestrated by graal) rather than widening `graal-run`.
- A Kyverno unable to bound the content of the CNPs created by graal-api: we fall back to static
  per-tenant egress profiles, declared in the baseline policy of `graal-run`.
