# ADR 0035 — `POST /unused` (`weird`) leaves the contract

**Date**: 2026-10-10 · **Status**: accepted (lot L01 of the "graal complete" program, Vincent's
request of 10/10: "no more functional gaps or 501s") · **Scope**:
`backend/protocol/src/main/resources/{merged.yaml,notification-v100.yaml}` · **Departs from**: rule 1
of `CLAUDE.md` and `backend/CLAUDE.md` ("every change to the contract is additive"), for this
single operation.

## Context

`POST /unused`, `operationId: weird`, tag `message`, "Send an message", is an operation of the
contract that no service ever served. Read in the legacy code (`team`, read-only, on 2026-10-06;
introduced by `1d16641aa` on 2024-06-28): in `notification-v100.yaml`, it was the ONLY active
reference to the schema `Message` — the real messages route is commented out there — and it only existed so
that the code generator of the time would emit the `Message` model. That generator no longer exists
(`clients/` deleted in C6, no generator in `protocol/`).

Since C7 it answered 501 `feature_disabled` through the contract fallback (`ContractFallbackRouting`),
with its reason in `backend/CLAUDE.md` ("Decided 501 fallback operations"). That is an honest
answer for a switched-off feature; for a dummy path, it is a lie: it says "this exists and
is switched off" about something that was never a feature. The generated client (`@graal/api`) derives from it a
hook `useWeird` that no screen can use.

## Decision

1. The operation is **removed** from `merged.yaml` and `notification-v100.yaml`. The path `/unused`
   now answers like any unknown path (404): it is no longer an operation of the contract.
2. The schema `Message` **stays** in the components: it is a schema addition, not an operation, and
   removing it would gain nothing (rule "the contract only grows" for everything else).
3. `operations-without-router.txt` loses the line `POST /unused weird`; `ContractStabilityTest` counts
   the operations after lot L01 (365: −1 for this one, +2 for `stripeWebhook` and
   `updateTransaction`).
4. **This is the only exception.** The additive rule remains intact: no other operation leaves the
   contract without an ADR showing, as here, that it never had a function or a caller.

## Verification

- No caller: `git grep -n "weird\|/unused"` outside `protocol/` only finds the fallback inventory
  and the line of `backend/CLAUDE.md` (updated), and `web/` does not call it (the generated client
  is regenerated without `useWeird`).
- `ContractStabilityTest`, `OpenApiContractCoverageTest`, `WritesRequireAPermissionTest` green at the
  lot's `verify` (proof: PR of lot L01).

## What would change our mind

An external client that would call `POST /unused`: none is known (the operation never
returned anything but 404 then 501).
