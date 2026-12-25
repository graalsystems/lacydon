# ADR 0028 — Workspaces are served by graal-api: a Deployment and a Service in `graal-run`, authentication and permission checked by graal-api

**Date**: 2026-10-02 · **Status**: accepted (orchestrator, 2026-10-02) · **Scope**: `backend/app` (Kubernetes scheduler,
`WorkspaceProxyFilter` relay), `web/apps/console` ("Open" button), `deploy/` (image keys),
`backend/CLAUDE.md` rules 8 and 9 · **Workstream**: C13

## Context

`KubernetesWorkspaceSchedulerAdapter` creates, per workspace, in `graal-run`:

- a `dockerconfigjson` Secret (contrary to rule 9);
- a ServiceAccount and a RoleBinding to the ClusterRole `edit` (contrary to rule 8). The workspace's
  user code therefore controlled the whole run namespace;
- an Ingress, and sidecars from outside Harbor (`nginx:1.14.0`, `janeczku/go-dnsmasq`,
  `quay.io/oauth2-proxy`), which Kyverno `only-harbor-images` refuses.

The per-workspace oauth2-proxy **authenticated without authorizing**: `--email-domain=*` let in
any user of the tenant's realm, whatever their permissions on the workspace. Behind it,
code-server ran with `--auth none`.

The keys `graal.runtime.images.vscode` and `.jupyter` are empty: both types answer 501.

## Options

| | Option | Per-workspace authorization | Objects in `graal-run` | Cost |
|---|---|---|---|---|
| A | **graal-api does the relaying**, with a signed session cookie issued after the RBAC check, and the tool's credential added to each request | Yes: graal's RBAC | Deployment, Service, NetworkPolicy | M |
| B | One oauth2-proxy per workspace, image copied into Harbor | No: oauth2-proxy knows nothing of graal's RBAC (at best Keycloak groups, which do not exist per workspace) | + a Secret for the OIDC client, + an Ingress | S, but keeps the flaw |
| C | A single oauth2-proxy in `graal` + `auth_request` to graal-api | Yes | Deployment, Service | L: one more component, an nginx configuration per workspace or dynamic routing |

And, for A, **where to serve the workspace**:

| | Host | Verdict |
|---|---|---|
| A1 | `app.<domain>/api/w/<id>/`, the console's origin | **Refused** (security review of 2026-10-02, blocking). The workspace code (HTML/JS output of a cell, VS Code extension) runs on the console's origin. It can replay an `authorize prompt=none` in an iframe and read the `code` on the console's return URI, thus stealing the token of whoever opens the workspace, up to the tenant administrator |
| A2 | A `ws.<domain>` host common to all workspaces | Refused (orchestrator). A page of workspace A can call `/w/B/` with B's cookie if the victim opened B within the hour: lateral movement between workspaces |
| A3 | **One host per workspace**, `<id>.ws.<domain>` | **Adopted**: one origin per workspace, neither the console's nor another workspace's |

## Decision

**Option A, host A3.**

1. **Objects** created in `graal-run`: a NetworkPolicy, a Deployment and a Service, nothing
   else. No dedicated ServiceAccount (the pod runs under `graal-runner`, with
   `automountServiceAccountToken: false`), no RoleBinding, no Secret, no Ingress, no
   ConfigMap, no sidecar. The pods comply with PSA restricted and their `emptyDir`s are
   bounded (10 Gi and 1 Gi). User-supplied labels, environment and affinity are not
   rendered.
2. **Host**: `https://<id>.<platform.workspace.domain>/` (dev: `<id>.ws.dev.graal.systems`). The
   ids are UUIDs, hence valid DNS labels. A wildcard VirtualServer, with the host in
   quotes as NGINX requires, routes the whole host to graal-api. The wildcard certificate is
   issued by the tenant's DNS-01 Issuer. `public_url` is this address: the contract does not
   change. On a workspace's host, graal-api serves ONLY the relay, never its own routes.
3. **Opening**, in two steps:
   - on the application host, `POST /api/w/<id>/_session` (Bearer token, `X-Tenant`) checks
     `/workspace/edit` (Owner, Contributor; Reader refused: opening a workspace means executing
     code in it). It returns the address `https://<id>.<domain>/_graal/open?ticket=…`, with a signed,
     single-use ticket, valid for 60 s. No cookie is set on the console's origin;
   - on the workspace host, `/_graal/open` consumes the ticket. It sets the cookie `__Host-graal_ws`
     (host-only through its prefix, `HttpOnly`, `Secure`, `SameSite=Strict`, 1 h) and redirects to `/`, with
     `Referrer-Policy: no-referrer`.

   Without a valid cookie for THIS workspace: 401, and the workspace is not reached. A replayed, expired
   ticket, or one presented on another host: 401.
4. **The tool's credential**, derived and never stored: `HMAC-SHA256(key, "tool:<type>:<id>")`.
   The image is pulled by digest (`repo:tag@sha256:…`, ADR 0030); a tag alone is refused.
   - Jupyter: `JUPYTER_TOKEN` (variable, not argument); graal-api adds
     `Authorization: token <derived>`. Never an empty token.
   - code-server: `--auth password` with `HASHED_PASSWORD=<derived>` (code-server's SHA256
     method); graal-api adds the cookie `code-server-session=<derived>`. Never
     `--auth none`.

   - RStudio (v1.1, 2026-10-02): the free edition has neither token nor authentication header. Never
     `--auth-none`: `rserver` requires a form login, checked by `graal-auth-helper`
     (`--auth-pam-helper-path`). It only admits the container user with
     `GRAAL_TOOL_CREDENTIAL` = the derived credential; without it, the image refuses to start.
     graal-api opens the session in place of the browser at ticket exchange time
     (`/auth-sign-in` for the CSRF token, then `/auth-do-sign-in`). It then returns RStudio's
     cookies, without `Domain`, on the workspace host; they are relayed by allow list. A login
     failure answers 502, without any cookie. Before logging in, graal-api checks that RStudio
     DEMANDS a login (`GET /` without a session → `auth-sign-in`): an earlier image, in
     `--auth-none`, is never opened. RStudio's login page is never relayed:
     401 "reopen from the console", so that no password is ever typed there. The credential
     goes into a file (umask 077) then leaves the environment: the R session does not inherit it.
     The startup script refuses any `--auth-*` option. Accepted residual: RStudio's
     cookies can be set on the parent domain by a neighboring workspace (same family as the
     shared domain residual). At worst, it is a denial of service on the RStudio session: `user-id` is
     signed with a key specific to the pod.

   - Grafana, Superset, Metabase, Zeppelin (v1.2, 2026-10-19). One Harbor container each (signed
     images from `runtime-images/`), configured to listen on **8080** (the only port opened by the infra along with
     4180, 8888 and 8787). At ticket exchange the relay checks that the tool REFUSES without the credential and
     accepts with it; otherwise 502, no cookie. Login pages are never relayed (401
     "reopen from the console"), and `WWW-Authenticate` is stripped from responses.
     - Grafana: basic authentication only, account `graal`, password = the derived credential
       (`GF_SECURITY_ADMIN_PASSWORD`); graal-api adds `Authorization: Basic …`. No anonymous access, no
       sign-up, no JWT, no `auth.proxy` (its allow list is bound to an ADDRESS, that of the
       graal-api pods changes; a forged user header from another `graal-run` pod would get through).
       No Grafana cookie relayed. `/login` never relayed.
     - Superset: the image's `AUTH_REMOTE_USER`, but the `X-Graal-User` header is only believed with
       `X-Graal-Tool-Credential` = the derived credential (constant-time comparison, WSGI middleware
       written at startup into `/tmp`, `SUPERSET_CONFIG_PATH`); without a credential, refusal to start.
       graal-api opens the session at ticket exchange (`/login/`, then `/api/v1/me/` = 200) and returns
       Flask's `session` cookie (`Secure`), the only cookie relayed. Both headers from the browser
       are removed.
     - Metabase: the OSS edition has neither an identity header nor SSO (paid). Local account
       `graal@workspace.invalid`, password = the derived credential, BOOTSTRAPPED by graal-api at the
       first opening (`/api/setup`) then login (`/api/session`) on each ticket exchange;
       only `metabase.*` cookies relayed. The credential is never in the pod. Residual: before the
       first bootstrap, whoever reaches the pod can bootstrap it (the setup token is public in
       Metabase); the workspace's NetworkPolicy only opens it to graal-api, and a Metabase bootstrapped
       by someone else refuses graal-api's login (502, never opened).
     - Zeppelin: Shiro `authcBasic`, one user `graal` = the derived credential (`shiro.ini` written
       at startup, umask 077, the credential then leaves the interpreters' environment);
       graal-api adds `Authorization: Basic …`. The image rewrites any `bind()` on 0.0.0.0 to the
       loopback: the server listens on the pod IP. The `/ws` WebSocket is not under Shiro:
       it requires the Zeppelin ticket, which only the authenticated API delivers (checked: anonymous refused,
       wrong ticket → `SESSION_LOGOUT`), and the workspace origin (`ZEPPELIN_ALLOWED_ORIGINS`).
       Static pages (the application shell) are served without authentication.

     Checked on 2026-10-19 locally (docker, Harbor images by digest, no cluster): without a
     credential or with a wrong one, 401 (Grafana, Superset, Zeppelin, Metabase); with it, 200.

   Checked on the `graal-runtime/*` images on 2026-10-02: without a credential or with a wrong one,
   one gets 403 (Jupyter) or a redirect to `/login` (code-server); with the derived
   credential, 200.
5. **Relay**:
   - the host is read from the RAW `Host` header, the one NGINX matched to the VirtualServer,
     never from the URI that `ForwardedHeaderTransformer` rewrites from forgeable `Forwarded` headers.
     Any host under the workspaces domain that is not a workspace (`a.b.<domain>`, invalid label)
     answers 404. With the relay off, the security chain refuses the whole workspaces domain;
   - graal's cookie, the `Authorization`, `X-Tenant` and the browser's `X-Forwarded-*` are
     never forwarded. Only the tool's cookies go through (`_xsrf`, `username-*` for
     Jupyter; `vscode-*` for code-server);
   - `Host` is forced to the workspace's public host; `Origin` is only forwarded if it is already
     its own;
   - **CSRF**: a write (method other than GET, HEAD or OPTIONS) requires
     `Sec-Fetch-Site: same-origin` and, if present, the workspace's `Origin`. Otherwise: 403. The tool
     believes it is authenticated by token, since graal-api injects it, and skips its own XSRF check;
     `SameSite` does not separate workspaces, which are same-site;
   - responses lose hop-by-hop and `Access-Control-*` headers; a `Set-Cookie` loses its
     `Domain`, a cookie named like graal's is removed, and `X-Accel-*` headers (interpreted
     by NGINX) are deleted;
   - a WebSocket is only accepted from the workspace's origin, and it is closed when the
     session expires.
6. **Key**: `WORKSPACE_SESSION_KEY` in the vault → `GRAAL_PLATFORM_WORKSPACE_PROXY_COOKIE_SECRET`,
   at least 16 bytes (32 recommended). One use per prefix (`tool:`, `ticket:`, `session:`).
   Absent, too short, or without a configured domain: **501 `feature_disabled`**, like an empty
   image key.
7. **Network**: the workspace's NetworkPolicy is that of a run (`RunNetworkPolicies`), with
   the workspace as selector. Ingress is only opened to graal-api pods
   (`graal.run.network-policy.platform-api-labels`, default `app=graal-api`). Egress is that
   of a run: DNS, platform, and the S3/RGW CIDRs (a notebook reads the demo data like a
   job).
8. **Duration**: the relayed WebSocket goes through a VirtualServer whose `read-timeout` is
   `api.ingress.longPollTimeout` (3600 s), like the API.
9. **Scope of the permission**: per workspace, not per project. A workspace has no `project_id`,
   neither in the contract nor in the database. Two refusals are guaranteed: the user without `/workspace/edit` on
   **this** workspace, and a user of another tenant. Attachment to a project is debt 41
   of `backend/CLAUDE.md`.

## Consequences

- **Revocation**: a removed permission takes effect when the cookie expires, at most 1 h, WebSocket
  included.
- **Tickets**: the memory of consumed tickets is local to the process. With several
  graal-api replicas, a ticket could be replayed once per replica during its 60 s.
  Dev runs with one replica. To be revisited (shared state) before moving to several.
  **Note of 2026-12-24**: done. The consumed tickets are now in the database, so a ticket is
  exchanged once whatever the number of replicas.
- **Load**: all workspace traffic goes through graal-api. It is enough for a few dozen
  workspaces; beyond that, the relay will be extracted into a dedicated component, without changing its shape.
- **Dated debt (2026-10-02) — rotation of the derived credential**: it is valid for the whole life of
  the workspace. It is readable in the Deployment spec (`get deployments` on `graal-run`, reserved
  to the SA graal-api) and, from the workspace terminal, by whoever opened it. It is only useful with
  network access to the pod. The NetworkPolicy closes that access, provided the
  `graal-run` baseline stops opening intra-namespace traffic (ADR 0019, infra PRs #790/#798: not yet effective
  on dev). To do: a generation stored in the derivation, renewed at every permission
  removal and every restart.
- **Residual (2026-10-02): shared registrable domain.** `*.ws.dev.graal.systems` shares the
  registrable domain of the console and Keycloak. A workspace's code can therefore set
  cookies on the parent domain (`graal.systems`). The `__Host-` prefix prevents forging graal's
  cookie, and the cookies relayed to the tool are allow-listed. However, a Keycloak or
  console cookie can be masked (denial of service, fixation on a cookie without
  `__Host-`). The complete countermeasure is a registrable domain dedicated to workspaces, ideally
  listed on the Public Suffix List (like `githubusercontent.com`). This is an architecture
  decision, to be made before prod.
- **Prerequisites outside git**: the wildcard DNS `*.ws.<hostPrefix><domain>` to the ingress, and
  `WORKSPACE_SESSION_KEY` in the vault.
- The other types (sas-studio, livecoding…) remain 501: their template will be redone on this model
  when they are requested. Grafana, Superset, Metabase and Zeppelin have been since 2026-10-19
  (§4, v1.2).
- Rules 8 and 9 of `backend/CLAUDE.md` no longer have an exception for workspaces.
