# ADR 0005 — A startup guard against `<no value>` secrets

**Date**: 2026-09-24 · **Status**: accepted · **Scope**: `deploy/graal`

## Context

The Infisical operator **does not fail** on a key absent from the vault. It
materializes the literal string `<no value>` in the Secret, and the `InfisicalSecret`
declares itself `ReadyToSync=True`.

The result is the worst diagnostic case: a literally wrong password,
a 401 on the Keycloak side or an `AccessDenied` on the S3 side, and **no red indicator**
anywhere — neither in the CR, nor in the Secret, nor in the Application status.
The `backend/ENV.md` contract has ~31 keys; a single missing one is enough.

## Decision

A `preflight-secrets` initContainer in the `graal-api` pod. It reads
`graal-app-secrets` through `envFrom`, checks that each key of
`api.requiredSecretKeys` is present **and different from `<no value>`**, and exits
in error naming the faulty keys — **never their values**.

It reuses the **API image**: no extra pull, no extra Harbor
project, and `eclipse-temurin:25-jre` has a `/bin/sh` (Java 25 LTS foundation, D5).

## Consequences

- A missing key gives an `Init:Error` pod and a message that states the key, the
  project, the environment and the Infisical folder. Instead of a 401 somewhere,
  later.
- The list is **deliberately short** (7 keys, those without which nothing can
  work) and not all 31: a guard that fails on an optional key
  would block a legitimate startup, and people would end up disabling it.
- Can be disabled with `api.preflight.enabled: false`, but is not by default.
- This guard does **not** cover Keycloak: its keys are substituted at realm
  import, and Keycloak would write `<no value>` as a client secret without flinching.
  Known blind spot, not addressed here.
