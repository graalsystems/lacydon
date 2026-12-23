# ADR 0112: The OAuth token of an `http` connection is obtained by the run, in a platform init container

**Date**: 2026-11-05 · **Status**: proposed (request of 2026-11-05: "bound jobs must receive a valid bearer
token without the customer's credentials ever being in the job") · **Completes**:
[ADR 0109](0109-jobs-bind-their-connections.md) (bound connections: closes the first point of "What remains"),
[ADR 0071](0071-data-connections-of-a-project.md) (connections of a project, test by an ephemeral run) ·
**Model**: [ADR 0105](0105-graal-as-the-way-out-of-hadoop.md) (the keytab does not leave the `kinit` init container) ·
**Does not touch**: the `none`, `bearer`, `basic`, `header` modes; the other connection families.

## Context

An `http` connection can only carry a static header or token. The APIs queried by the client360 jobs
(Microsoft Graph, Google Analytics) require a short-lived OAuth 2.0 token, obtained:

- from **Microsoft Entra** by `client_credentials` (RFC 6749 §4.4):
  `POST https://login.microsoftonline.com/<tenant>/oauth2/v2.0/token`, `client_id`, `client_secret`,
  `scope=https://graph.microsoft.com/.default`;
- from **Google** by a service account: a JWT assertion signed RS256 with the account's private key, exchanged
  (RFC 7523, `grant_type=urn:ietf:params:oauth:grant-type:jwt-bearer`) at `https://oauth2.googleapis.com/token`.

Today these jobs copy the client secret or the key into their own secrets and do the exchange themselves: the
user's code holds the durable credential. graal-api, for its part, has **no generic Internet egress** in dev and
in prod (measured on 2026-11-04, hence the testing of connections by an ephemeral run): it cannot obtain the token.

## Decision

1. **Contract (additive).** Two values of `auth_type`: `oauth2-client-credentials` and `oauth2-jwt-bearer`. Four
   `DataConnection` fields, `NON_EMPTY`, specific to these two modes (cleared otherwise):
   - `token_url` (required): `https://host[:port]/path`, without query, without fragment, without credential;
   - `client_id`: the client identifier (`client_credentials`, required); the issuer `iss` of the assertion
     (`jwt-bearer`, the service account address), optional if the secret is a Google JSON key (its
     `client_email`);
   - `scope`: scopes separated by a space (RFC 6749 §3.3); optional for `client_credentials`, required for
     `jwt-bearer` (Google requires it);
   - `token_subject` (`jwt-bearer` only, optional): the `sub` of the assertion (domain-wide delegation).

   Additive columns of `s_system.data_connection`; `auth_type` goes from 16 to 32 characters.

2. **The secret** (`secret_id`, like any connection): the client secret (`client_credentials`); the service account
   key (`jwt-bearer`): the JSON file that Google hands out (`private_key`, `client_email`, `private_key_id`), or a
   lone PKCS#8 PEM key (then `client_id` is required). RSA of at least 2048 bits. **The secret binds BOTH hosts to which
   what it protects is sent** (immutable labels, canonical `host:port` form, checked at connection creation,
   at every test (direct or by a run) and at every launch of a bound run):
   - `lowcode-host` = the destination of `token_url` (`host:443`), where the client secret or the assertion goes;
   - `lowcode-api-host` = the destination of `base_url`, where the obtained **token** goes (review of 2026-11-05).
   Without the former, whoever modifies the connection would change `token_url` and have the client secret sent elsewhere; without the
   latter, they would change `base_url` (without reading the secret) and a third party who launches the test or the job would send the bearer
   token to a host of their choosing. `base_url` is `https` in these two modes (the token never goes in clear).

3. **The token of a bound run** (`connection_bindings`, ADR 0109) **is obtained by the run, never by graal-api.** A
   platform init container, `connection-token` (image `toolbox`: bash, curl, jq), reads what it must send by
   `secretKeyRef` from the run Secret (key `token.<P>`, a prefix distinct from `binding.`: the main container's variable
   list never references it), makes **one** `POST` per binding (`--proto =https`, TLS 1.2+, 10 s connect, 30 s in
   total, response ≤ 1 MiB, three attempts on a network failure, a 429 or a 5xx), and writes into an **in-memory**
   `emptyDir` (1 MiB): `<P>_TOKEN`, `<P>_AUTH_HEADER` (`Bearer <token>`), `<P>_TOKEN_EXPIRES_AT` (epoch, if
   `expires_in`). The main container mounts this volume **read-only** under `/var/run/graal-connection-tokens`.
   - Variables: in clear `<P>_TYPE`, `_ROLE`, `_BASE_URL`, `_URL` (same value, 2026-11-06), `_AUTH_HEADER_NAME=Authorization`, `_TOKEN_URL`,
     `_CLIENT_ID`, `_SCOPE`, `_TOKEN_FILE` and `_AUTH_HEADER_FILE` (the paths); **`<P>_TOKEN`, `<P>_AUTH_HEADER` and
     `<P>_TOKEN_EXPIRES_AT` are exported from the files** by the `secrets.env.sh.ftl` fragment, which the platform's
     `run.sh` scripts (python, bash, dbt, dlt, JVM, spark…) and the `command` of a docker job already execute. A docker job
     WITHOUT a `command` (image entrypoint) reads the files.
   - The script is FIXED, without `set -x`; it never prints the body, the token or the secret: on failure, the name of
     the binding, the HTTP status and the OAuth error code (`invalid_client`, filtered `[a-z_]`). A failure fails the
     run before the main container. The token is checked (bearer `token_type`, RFC 6750 characters).
   - **The client secret and the assertion never reach the main container**; no other init container
     sees them (`TemplateComplianceTest#connectionTokenSecretStaysInTheTokenInitContainer`).

4. **The JWT assertion is signed by graal-api at launch** (RS256, `aud` = `token_url`, `iss`, `scope`, `sub`,
   `iat` = now, `exp` = `iat` + 3600 (Google's ceiling), `kid` = `private_key_id`). It is the assertion, not the
   key, that goes into the run Secret. Reasons: the private key is the customer's most durable credential, it no longer leaves
   graal-api; `toolbox` does not have the `openssl` tool and Python's standard library does not sign with RSA. This is
   not the "token computed by graal-api" that ADR 0109 rules out: graal-api does not call the provider and issues no
   token, it signs the client's proof (RFC 7523 §3), without network. **Price**: the pod must start less than an hour
   after the launch; beyond that, the provider answers `invalid_grant` and the run fails, naming it.

5. **Network egress**: the `token_url` host is opened like the `base_url` one (`RunConnections`): exact name on
   443/TCP by the run's CiliumNetworkPolicy, or service rule if it is in the cluster. No IP, no wildcard, no other
   port (400 `RUN_CONNECTION_INVALID` at launch).

6. **Permissions**: those of ADR 0109, without exception. The job's IDENTITY has `/secret/read` on the secret, which carries
   `graal.systems/project` = the job's project, `lowcode-host` = the `token_url` host and `lowcode-api-host` = the
   `base_url` host; otherwise 400
   `RUN_CONNECTION_INVALID` that names the permission and the labels. To an untrusted infrastructure: 400
   `INFRASTRUCTURE_NOT_TRUSTED`; to a device: refusal. Continuous job, image build: refusal (unchanged).

7. **Testing a connection** (`POST …/connections/{id}/test`) obtains a token then makes its `GET` with it:
   - by an ephemeral run (dev, prod): the platform probe (`graal_probe_http.py`) receives the client secret or
     the signed assertion through `GRAAL_PROBE_SECRET` (as today), posts to `token_url`, then queries `base_url`.
     The `GRAAL_PROBE` line gains `token_status` (integer) and the `token` error (closed list); the message stays fixed,
     recomputed by graal-api ("token endpoint refused the credentials: HTTP 401", "token endpoint unreachable …");
   - in direct call (`graal.connections.test-in-run.enabled=false`, k3d, on premises): graal-api does the same exchange
     for the test and the inspection (these are not runs), the `token_url` host passing the same destination
     policy as `base_url`.

## Alternatives ruled out

- **The client secret or the key in the main container** (proposal of ADR 0109, "the run does the exchange itself"):
  the user's code would hold the durable credential; here it only receives a short-lived token.
- **The private key in the init container**, signed by `openssl`: an image to rebuild before any use, and the key
  in etcd for the life of the Job, where a one-hour assertion is enough.
- **graal-api obtains the token and hands it to the run**: no Internet egress in dev and prod, and graal-api would become
  a client of every identity provider of every tenant.
- **A sidecar that renews the token**: a Job with a container that never terminates never goes `Complete`
  (the `reaper` defect, debt S6); a native sidecar (`restartPolicy: Always` of init containers) remains possible,
  see "What remains".
- **`lowcode-host` = destination of `base_url`**: see 2.

## Security

- The client secret and the assertion are only in the run Secret (`ownerReference` to the Job, ADR 0025) and
  the environment of `connection-token`; the token, which the job code must receive, lives in an in-memory volume that
  disappears with the pod. Nothing in the rendered Job, a ConfigMap or a log.
- **No value of a binding is expanded by Kubernetes** (review of 2026-11-05): `$(NOM)` in a `value`
  reads an ALREADY declared variable of the container. In `connection-token`, all clear values (URL, client, scope)
  precede all proofs (`GRAAL_OAUTH_<n>_PROOF`); in the main container, the clear values of the bindings
  precede any variable read from a Secret; and each is escaped at rendering (`$` → `$$`, rendered literal), a defense
  independent of validation. Without this, a scope `$(GRAAL_OAUTH_0_PROOF)` on a binding B (token endpoint of its
  author) received the client secret of binding A (`TemplateComplianceTest#bindingValuesNeverExpandAnotherVariable`).
- The issuer read from a JSON key (`client_email`) follows the shape of `client_id`; `curl` goes with `-q` (no
  `~/.curlrc`) and `--globoff`.
- What the job receives is bounded by the provider (scopes, duration ~1 h): the boundary remains that of ADR 0109,
  "whoever edits a job carrying identity X obtains what X reads": here a token, not the secret.
- `backend/CLAUDE.md`, rule 9: written and bounded exception.

## What remains

- **No renewal**: an Entra token lives 60 to 90 min, a Google token 1 h. A longer run must know this
  (`<P>_TOKEN_EXPIRES_AT`). Lead: a native init container `restartPolicy: Always` that rewrites the files.
- Client authentication methods not supported: `client_secret_basic`, `private_key_jwt`, mTLS;
  the `audience` parameter (Auth0); keys other than RSA.
- Workflow `http` steps (`WorkflowHttp`, call BY graal-api): a connection of these two modes is refused there, naming
  it. Low-code: not concerned (it reads secrets, not `http` connections).
- Console: input of the four fields and of the secret's `lowcode-host` label (= `token_url` host).
- DIRECT probe (k3d, on premises): the `token_url` host is checked by the destination policy then resolved a
  second time by the HTTP client (DNS rebinding possible between the two): a pre-existing defect of `HttpConnectionProbe`,
  which `WorkflowHttp` closes by pinning the checked address; to be done the same way.
- **Not verified**: a real Entra, a real Google (only a local fake OAuth server has answered), k3d, dev, prod.

## Tests

- `OAuthTokensTest`: RS256 assertion verified with the public key (header, `kid`, claims, `exp` = `iat` +
  3600), Google JSON key and PKCS#8 PEM, refusals without the value (unreadable key, RSA < 2048, divergent or absent issuer).
- `HttpConnectionProbeOAuthTest`: REAL exchange of both modes by the direct probe against a local fake HTTPS OAuth
  provider (`app.testing.FakeOAuthServer`, the JDK's `HttpsServer`, which VERIFIES the assertion with the public key), then
  GET of the API with the token; refusal named by its status; `token_url` host subject to the destination policy.
- `DataConnectionsOAuthTest`: shape of the fields, clearing outside the mode, secret bound to the `token_url` host (and refused
  when bound to `base_url`).
- `ConnectionBindingsTest` (five OAuth cases): clear variables only, key `token.<P>`, assertion signed at
  launch and verified, refusal without `/secret/read` or secret bound elsewhere, reserved names against `options.env`.
- `RunConnectionsTest#oauthTokenEndpointIsOpened`: FQDN of the token endpoint, or cluster service rule.
- `TemplateComplianceTest#bindingValuesNeverExpandAnotherVariable`: two bindings, scope `$(GRAAL_OAUTH_0_PROOF)` on
  the second: proofs declared after all values, values escaped as `$$`, in the init and main containers.
- `DataConnectionsOAuthTest#secretBoundToTheTokenHost`, `ConnectionBindingsTest#oauthSecretMustBeBoundToTheTokenHost`:
  secret without `lowcode-api-host`, or bound to another API host (`base_url` moved) → refusal.
- `TemplateComplianceTest#connectionTokenSecretStaysInTheTokenInitContainer`: the secret does not leave
  `connection-token`, the main container mounts the volume read-only, PSA restricted.
- `ConnectionTokenScriptTest`: the init container script EXTRACTED from the rendered Job, run in bash (curl, jq) against two
  fake HTTPS providers (`CURL_CA_BUNDLE`): both modes, assertion verified server-side, 0440 files, a
  503 failure retried, an explicit refusal (`HTTP 401 (invalid_client)`) without the secret or the body; then the fragment
  `secrets.env.sh.ftl`, in bash AND in sh, exports `<P>_TOKEN`, `<P>_AUTH_HEADER`, `<P>_TOKEN_EXPIRES_AT`.
- `ConnectionTestRunsTest#oauth` and `test_graal_probe_http.py` (outside Maven, local HTTPS token endpoint): the probe in
  a run (token then GET, `token` refusal + `token_status`, neither secret nor body printed).
- Goldens: the 39 `run.sh` that include `secrets.env.sh.ftl` regenerated (the only addition is the token export).
