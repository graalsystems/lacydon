# ADR 0116 — Keycloak, the Polaris admin tool and Starburst move to derived images for TLS trust

**Date**: 2026-11-12 · **Status**: accepted (Vincent Devillers, "continue", 2026-11-12) · **Scope**:
`runtime-images/{keycloak,polaris-admin-tool,starburst}`, the CI triggers,
the CI image mirrors, `.trivyignore.yaml` · **Extends** the "Clarification of 2026-11-11"
of [ADR 0087](0087-iceberg-catalog-polaris-rather-than-lakekeeper.md) (Polaris server)

## Context

CVE-2026-114820 and CVE-2026-114406: the keys of eight eMudhra intermediates are compromised; any JVM that
trusts the emSign roots accepts a forged certificate (openjdk.org/emudhra). The Polaris server has been
fixed since 2026-11-11 (derived image, `graal-runtime/polaris`). Three platform images still carry
the defect (measured on 2026-11-12):

| Image | Where | JVM and store | Before |
|---|---|---|---|
| `quay.io/keycloak/keycloak:26.7.4` (`quay-proxy` proxy) | `deploy/keycloak`, two replicas in dev and prod | Red Hat OpenJDK 21.0.12.1, `/etc/pki/ca-trust/extracted/java/cacerts` | 146 entries including 4 emSign; `ca-certificates` 2025.2.80 (CVE-2026-114406, CRITICAL) |
| `graal/polaris-admin-tool:1.8.0` (copy) | `bootstrap` initContainer of Polaris, dev and prod | Red Hat OpenJDK 21, same store | same; narrowed exception of `.trivyignore.yaml` (due 2026-12-07) |
| `starburst-proxy/…/starburst-enterprise:482-e.6` | a tenant's Starburst engine, dev only | Temurin 25.0.4.1 under `/usr/lib/starburst/jvm` (trivy does not see it) | 118 entries including 4 emSign |

Keycloak is the most exposed: OUTBOUND TLS to the tenants' external identity providers and to the SMTP
relay.

## Decision

1. **One derived image per component, which changes ONLY TLS trust**, on the model of
   `runtime-images/polaris`: same base at the same digest, `ca-certificates` 2026.2.92 when the image has a
   package manager (the fixed package keeps five emSign anchors), removal by PATTERN of the
   eMudhra/emSign anchors (Red Hat blocklist + `update-ca-trust`, or `keytool -delete` for a separately installed
   JRE), and a GUARD that fails the build if any remains. Identity, command and configuration unchanged.
2. **Keycloak**: the upstream is a ubi9-micro (no microdnf, no rpm, `trust` unusable for lack of libp11-kit).
   A build stage on a UBI 9.8 already in Harbor (the `graal/polaris:1.8.0` copy) downloads the signed
   package, installs it into a copy of Keycloak's trust files (`rpm --root`, rpm database included:
   that is what trivy reads), applies the blocklist there, and the final stage receives only those files.
   No `kc.sh build` is added: the chart launches `kc.sh start` without `--optimized`, as before.
3. **The Polaris admin tool**: the Dockerfile of `runtime-images/polaris`, apart from the base;
   `polaris-admin-tool.env` now points to this Dockerfile (`VALUES`), like `polaris.env`.
4. **Starburst**: Dockerfile and local proof only, **no Trigger** (line written in
   the CI checks): SEP is proprietary, and the derived-image
   chain publishes to `graal-runtime`, a PUBLIC project (redistribution); graal-api only pulls a Starburst image
   with a Secret under `starburst-proxy/`, with the `graal-starburst-puller` robot alone.

## Consequences

- Two Triggers (`graal-runtime-keycloak-trigger`, `graal-runtime-polaris-admin-tool-trigger`) arrive in the
  same commit as their Dockerfiles: they do not yet exist on the cluster at the push of the merge, it is the
  NEXT commit touching each folder that launches the first build (measured with Polaris, #812).
- **Keycloak 26.7.4 has FOUR other CRITICALs** (Java jars, unrelated to eMudhra: netty-handler
  CVE-2026-75595, bcprov ×2 CVE-2026-8763, freemarker CVE-2026-84939; Trivy 0.75.0, 2026-11-12). The CI's
  blocking scan will go red on the derived image as long as it starts from 26.7.4. Keycloak **26.7.5** fixes them:
  the same derived image, `BASE` at 26.7.5, is at 0 CRITICAL (full local proof). Choosing the version is
  Vincent's decision (Keycloak upgrade in dev then prod, and `dev/compose.yaml`).
- The CVE-2026-114406 exception of `.trivyignore.yaml` STAYS, narrowed to the package: it now covers only
  the `graal/polaris:1.8.0` and `graal/polaris-admin-tool:1.8.0` COPIES, which the copy pipeline scans
  at each change of their `.env` and which are no longer pulled by any chart once the derived images are
  pinned. It falls with the return condition below.
- The `graal/polaris:1.8.0` copy also serves as Keycloak's build tool: changing the Polaris version
  requires carrying the digest over into the `BUILDER` of `runtime-images/keycloak/Dockerfile` (no check
  reminds you of it).

## What would change our mind

For each component, an upstream version whose store no longer carries any eMudhra anchor (the guard says so)
and, for the UBI bases, `ca-certificates` ≥ 2026.2.92: delete the folder and its Trigger, repoint
the pinning. Keycloak 26.8.2 is not there (ca-certificates fixed, but 1 emSign anchor left, measured on
2026-11-12).

## Not done yet

The first builds in CI, then repointing the pinnings (orchestrator: `keycloakx.image` of
`deploy/keycloak/values.yaml`, `polaris.adminToolImage` of `deploy/graal/values.yaml`), the prod sync
(Vincent), and any publication of the Starburst image.
