# ADR 0014 — The five contract decisions of S3

**Date**: 2026-09-25 · **Status**: accepted · **Scope**: `backend/protocol/`,
`backend/` (implementation), consequences for `web/apps/console` and `web/apps/mcp`

## Context

Four different workstreams — front-end patterns, MCP server — ran into the same
wall: the `merged.yaml` contract says one thing, the implementation says another,
and nobody had authority to decide. A fifth point, more dangerous,
had been seen by nobody because it is **invisible on mocks**.

Rule 2 of `CLAUDE.md` allows **additive** changes to the contract. The
five points below were decided by looking at **what the handler actually
does**, not what the YAML announces.

The contract stays stable: **198 paths, 342 operations, 263 schemas** in
`merged.yaml`, before as after. `common-v100.yaml` goes from 19 to 20 schemas
(addition of `FieldError`). Replayable check:
`graal.systems.app.contract.ContractStabilityTest`.

## 1. `Error` had no field level

**Finding.** `Error` carried `code`, `message`, `reason`, `hint`. No response
could say *which field* of a form was at fault. The console therefore
invented its own convention: one `mapServerError` per screen
(`web/apps/console/src/components/patterns/resource-form.tsx`), which guesses the
field from the message text.

**Decision.** Addition of an optional array `errors: FieldError[]`, where
`FieldError = { field, code, message }`. `field` is a **JSON Pointer**
(RFC 6901) relative to the request body (`/name`,
`/options/instanceType`) or the bare parameter name for a query
or path parameter (`resource_id`).

**Backward compatibility.** The field is `NON_EMPTY`: a global error comes out
**byte for byte** as before. Verified by a test on the real mapper.

**Implementation side.** `SharedErrorCodes.MISSING_PARAMETER` and
`WRONG_TYPE_PARAMETER` fill it on their own — their first argument *is* the field
name. The per-service `StandardErrorCodes` can follow as the port progresses:
`Error.withFieldError(String)` is the shortcut.

## 2. `GET /projects`: it is the **contract** that is right

**Finding.** The contract declares an array; `apps/console/src/mocks/handlers.ts`
returns a Spring page, with pagination parameters that the contract does not even
declare. One of the two is wrong.

**Decision — the mock is wrong.** `ProjectHandler#findProjects` does
`collectList()` then `bodyValue(List<Project>)`: a bare array. There is no
`Pageable`, no `PageImpl`, no `page`/`size` parameter on this route. It is
in fact the exception: `findJobsByProjectId` **is** paginated and the contract
says so (`PageUtils.getPageable(request)`).

**What the front end must do.** Align the MSW handler on an array. Proof
on the backend side: `ProjectHandlerTests#findProjects_json` already expects a JSON array
and it is green.

**Reservation.** `createProject` answers **201 Created** (with a `Location`) although
the contract announces 200. Not fixed here — it is a second addition, to be done with
the regeneration of the client. Flagged so it is not discovered screen by screen.

## 3. `Graph` exposes `compatible_framework`

**Finding.** The legacy deduced a graph's possible execution modes from
`metadata.compatible_framework` — a `framework -> boolean` map that the editor
set from the response of the low-code service
(`FrameworkVisitor.frameworks_list`). Nothing declared it in the contract, so
the console hardcoded `['pyspark', 'pandas']` for want of anything better
(`web/apps/console/src/features/jobs/job-types.ts`).

**Decision.** Addition of a **derived** `compatible_framework: string[]`, not of a
new storage. The source of truth remains `metadata`, the only persisted column
(`R2dbcGraphRepositoryAdapterImpl`):

- the getter derives it from `metadata` when the field has not been set;
- **both historical forms are read**: the legacy map
  `{"pyspark": true, "flink": false}` (only the true ones are kept, like
  `job-new.component.ts`) and the low-code list `["pyspark", "pandas"]`;
- the setter writes it back into `metadata`, so a round trip through the API
  preserves it;
- absent when the key does not exist — **not** an empty array, which would suggest
  "no possible mode".

## 4. `Notification1.vars`: it is the contract that was wrong

**Finding.** Declared `type: string` **while also carrying** `additionalProperties` —
inconsistent, and it is the `type` that generators follow. The MCP server therefore
sent a JSON string.

**Decision.** `type: object`, `additionalProperties: {type: object}`.
`graal.systems.notification.Notification#vars` is a `Map<String, Object>`, and
`Message.vars` just above in the same file is already declared that way.

## 5. `principal_type` / `principal_id`: **the front end is right**

This is the point invisible on mocks: if the backend expected something else, the
`Can` component would refuse everything in production while being green on mocks.

**What the backend really expects**, `AbstractRbacService#hasPermission` and
`R2DbcRoleRepositoryAdapterImpl#findPermissionsForPrincipalAndResource`:

| | |
|---|---|
| `principal_type` | `user`, `client` or `device` — the `AuthenticationType` in **lowercase** |
| `principal_id` for a user | the user's **internal** identifier, that of the `s_iam.user` table |

**`GET /me` returns exactly this object**: `UserHandler#findCurrentUser` returns
`((InternalAuthentication) a).getUser()`, and it is the same `User.id` that
`hasPermission` passes as `principal_id`. **It is neither the Keycloak `sub`, nor a
group.** The `sub` is used to *find* that user
(`findUserByRemoteUserId`), it is never written into `role_assignment`.

**So `user` + the `id` of `GET /me` is correct. The front end has nothing to change.**

Two details that matter for the MCP act:

- a **graal Application** created by `POST /applications` carries a `user` claim
  pinned to its owner: it is classified `USER` and its
  `principal_id` is that of the owner;
- the tenant's **"graal Application"** (`graal-agent`, set at provisioning)
  does **not** carry that claim: its `principal_type` is `client` and its
  `principal_id` is its `clientId`. It therefore has no permission as long as no
  assignment gives it one.

## Consequences

- The front end's `orval` client must be regenerated: `Error.errors`,
  `Graph.compatible_framework`, `Notification1.vars`.
- `apps/console/src/mocks/handlers.ts`: `GET /projects` must return an array.
- `apps/mcp`: `vars` can be sent as an object.
- Screens can replace their `mapServerError` with a reading of
  `error.errors[].field` — at the pace of the port, the current convention keeps
  working.

## What is NOT verified

None of this has been confronted with a running API: `graal-api` has never
served a request. The proofs are unit tests on the real mapper, on
the handlers (WebTestClient) and on the YAML.
