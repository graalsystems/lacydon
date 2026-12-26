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

## Clarification of 2026-12-26: each guard receives the keys it checks

The guard also runs in the pods of Trino and Polaris, and `envFrom` gave it the whole Secret there: the root of the
vault and the administration accounts entered pods that have no use for them. Each key of its list is now one `env`
entry (`secretKeyRef`, `optional: true`), and `deploy/check-rendered.py` refuses `envFrom: secretRef` in every chart.

`optional` keeps what the guard is for: without it, the kubelet holds the pod on the first missing key; with it, the
guard names them all. A Secret that does not exist therefore reads as "no key was found", in the log of the guard,
where the pod used to stay in `CreateContainerConfigError`.
