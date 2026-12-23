# ADR 0007 — A committed catalog of CRD schemas for kubeconform

**Date**: 2026-09-24 · **Status**: accepted · **Scope**: `deploy/`

## Context

`helm template | kubeconform -strict` is the check announced by `CLAUDE.md`.
But kubeconform only knows the types of the upstream Kubernetes schema. Our charts
render three **CRDs**: `VirtualServer` (k8s.nginx.org), `InfisicalSecret`
(secrets.infisical.com) and `postgresql` (acid.zalan.do).

Without a catalog, two behaviors, neither useful:

- as is: `could not find schema for VirtualServer`, counted in `Errors`;
- with `-ignore-missing-schemas`: the object is **skipped**, and the summary shows
  `Invalid: 0` — you believe you have checked.

Measured on 2026-09-24: a `VirtualServer` carrying `hosttypo:` instead of `host:`
passed the check. This is the trap the infra team had just paid for on
ArgoCD, Cilium and Kyverno.

## Decision

The schemas of the three CRDs are **generated from the cluster** (read only) by
`deploy/gen-crd-schemas.py` and **committed** in `deploy/schemas/`, following the
layout of the `datreeio/CRDs-catalog` catalog:
`<group>/<lowercase kind>_<version>.json`.

The generator performs two translations, without which the catalog would be of no use:

1. `x-kubernetes-preserve-unknown-fields: true` becomes
   `additionalProperties: true` — it is the only place where the CRD says "anything
   is allowed here", and dropping it would close a free-form field;
2. every other object that declares `properties` is **closed**
   (`additionalProperties: false`). This is what gives `-strict` its meaning:
   kubeconform does not inject this closing for a local catalog, it relies
   on already strict schemas (the default registry has separate
   `-strict.json` files).

`deploy/check-charts.sh` also fails if `Skipped` is non-zero: an unverified
type is a blind spot, not a success.

## Consequences

- The check runs **without a cluster and without a network**, and gives the same verdict
  tomorrow. That is the reason to commit rather than point to GitHub.
- It immediately caught a real defect: the `postgresql` CRD types its
  `resources` as `string`, so an unquoted `cpu: 2` is refused by the apiserver
  while `cpu: 500m` passes. The discrepancy would only have shown in prod.
- The schemas go stale when an operator is upgraded. Regenerate:
  `deploy/gen-crd-schemas.py --context dev`. The residual risk is a schema
  older than the cluster — a false negative, never a false positive.
- The schemas come from the **dev** cluster. If prod carried a different version
  of an operator, the check would validate against the wrong schema. To be revisited at J7.
