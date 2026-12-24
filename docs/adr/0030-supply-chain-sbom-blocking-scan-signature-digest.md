# ADR 0030 — Supply chain: SBOM, blocking scan, signature, images by digest

**Date**: 2026-10-02 · **Status**: accepted · **Scope**: the CI configuration (task
`graal-supply-chain`, the four pipelines, `secrets/cosign.yaml`), `.trivyignore.yaml`,
the CI checks, `deploy/graal` · **Answers**: review of 2026-09-28, §2.4.3, §2.4.4, R3.2

## Context

The review of 2026-09-28 noted: images pinned by **tag**, neither SBOM nor signature, Trivy
**informative** (the catalog's `trivy-fetch-report` ends with `exit 0`). The platform
catalog provides nothing more: no occurrence of cosign, syft, sbom or sigstore in
`infra` (origin/main 241449c, 2026-10-02), no Kyverno `verifyImages` rule, no signing
key, no Fulcio. And a Harbor tag can be rewritten: on 2026-10-02, `graal-console:eadd7aeb`
and `graal-site:eadd7aeb` no longer pointed to the digests recorded in the values on the day of
pinning.

## Decision

1. **A dedicated task, `graal-supply-chain`**, after `push-registry`, on the **digest**:
   syft (CycloneDX) → oras (SBOM as OCI referrer) → Trivy (CRITICAL verdict) → cosign.
   The four tools are pulled through the Harbor proxies and **pinned by digest**.
2. **Trivy scans the image, not the SBOM.** Measured on the prototype: `trivy sbom` on syft's
   SBOM does not see Debian packages (graal-runtime/python: 0 CRITICAL against 5 by
   `trivy image`). The SBOM is published; the verdict comes from the image.
3. **Blocking on CRITICAL, dated exceptions.** `.trivyignore.yaml` (native format): each
   entry has its date added, its author, its reason and an `expired_at` at most 90 days ahead;
   Trivy stops applying it at expiry. `check_trivyignore.py` (layer 5 of `check-ci.sh`)
   refuses the rest, including an expired entry. Only vulnerabilities that a rebuild
   does not fix are excepted, plus two short exceptions (14 days) when the fix
   belongs to another owner: graal-api's freemarker (`backend/`), graal-mcp's distroless
   base (`web/`).
4. **Key-based signature, without public transparency.** Cosign key in the vault
   (`graal` / `prod` / `/ci`), materialized by an InfisicalSecret. No keyless (no
   Fulcio trusts the CI's OIDC issuer); no public Rekor (a private image
   signature has no reason to appear there) — cosign v3 receives an empty
   signing-config. `SIGN_REQUIRED="false"` as long as the key is not set: the run says so
   (`SIGNED=false`), it does not keep quiet about it.
5. **The chart pulls by digest.** `graal.image` requires `image.digest` and renders
   `repo:tag@sha256:…`. `check-rendered.py` refuses a `graal/` or `graal-runtime/` image
   without a digest. Kyverno `only-harbor-images` accepts this form (server dry-run on dev).

## Consequences

- **Kaniko pushes before the scan**: a red image exists in Harbor, unsigned. The gate
  is the signature, and refusing to *pull* an unsigned image is a Kyverno
  `verifyImages` rule on the platform side — to be requested, not written here.
- **The runtime images referenced by `api.runtimeImages`** stay by tag: the
  scheduler appends `-gpu` to them as a suffix (`RuntimeImageResolver.resolve`), which a digest
  would break. Backend workstream.
- The signature has not run on Harbor: it awaits the key (action for Vincent). It is
  proven against a local registry (sign, attest, verify, refusal of another key).

## What would change our mind

- arm the signature: set the key, commit `deploy/cosign.pub`, `SIGN_REQUIRED: "true"`
  in the four pipelines;
- harden: `BLOCKING_SEVERITY: "CRITICAL,HIGH"` in the task.
