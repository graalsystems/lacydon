# ADR 0006 — The console and the API share a single host

**Date**: 2026-09-24 · **Status**: accepted · **Scope**: `deploy/graal`

## Context

The plan (§5) announces `app.` for "front end, `/api`, `/mlflow`". The console
image already assumes it: `web/apps/console/docker/Dockerfile` sets
`GRAAL_API_URL=/api` by default, and its CSP is
`connect-src 'self' ${GRAAL_CSP_CONNECT_SRC}`.

The other model — one host per service, like Ophélie (`app.` and `api.`) — is
possible but has a cost: CORS to configure and maintain on the backend side, an
`OPTIONS` preflight on every non-simple request, and `connect-src` to widen
in the CSP, which weakens precisely the protection it brings.

## Decision

**A single `VirtualServer`**, host `app.<hostPrefix><domain>`, three routes in
this order:

| Path | To | Why |
|---|---|---|
| `/api` | `graal-api` | the contract of the console image |
| `/mlflow` | `graal-api` | the MLflow facade is a module of the monolith (Feign loopback), same process |
| `/` | the console | SPA, catch-all — **last**, otherwise it captures everything |

`identity.` (Keycloak) remains a separate host: it is a browser document
redirect, not a `fetch` call, so `connect-src` does not have to name it.

## Consequences

- No CORS configuration on `graal-api`, and `connect-src 'self'` is enough.
- The notifications websocket and live log following go through the same
  upstream: `read-timeout`/`send-timeout` are raised to 1 h on the `api` upstream
  (the nginx default of 60 s would cut a silent connection, and the symptom
  on the console side would be "the logs stop", not an error).
- The `api` upstream **replays nothing** (`next-upstream-tries: 1`): there is
  only one replica, and replaying a `POST /jobs/…/run` would create two runs.
  **Note of 2026-12-24**: `graal-api` may now run with several replicas (chart default: one). The
  upstream still replays nothing, for the second reason alone.
- If one day the console has to live elsewhere (CDN, customer domain), CORS will have
  to be opened and the CSP widened **in the same change**: both together,
  never one without the other.

## Not verified

The websocket behavior of NGINX Inc.'s `ingress-nginx` through a
`VirtualServer` has not been observed on a cluster. The `read-timeout` /
`send-timeout` fields do exist in the CRD (read on 2026-09-24), but that
the `Upgrade` is relayed remains to be proven at the first deployment.
