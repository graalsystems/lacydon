# backend/ENV.md — backend environment variables (S0)

Every sensitive value from the legacy code has been replaced with a `${VAR}` placeholder
(see `../docs/securite/backend-secrets-trouves.md`).
This file is the **contract** between the code and Infisical.

- Infisical project: `graal` — environments `dev` / `prod` — folder **`/app`**
  (convention and naming: those of the operator's vault).
- The Infisical key **has the same name** as the environment variable: no environment
  prefix, no re-prefixing by folder.
- The code provides no default value: a missing variable ⇒ the Spring context
  refuses to start (this is deliberate; we do not want a silent fallback to a hardcoded credential).

> **Two dictionaries, and a bridge between them.** This file is the **Infisical** contract: the
> names of the keys **in the vault**, and where each value comes from. It is **not** the list of names
> the application reads — those are prefixed `GRAAL_` and live in
> `app/src/main/resources/{application,graal-defaults}.yml` (`feign-loopback.yml` disappeared at C6). **The chart is what
> bridges** the two ([ADR 0013](../docs/adr/0013-the-chart-follows-the-application.md)).
> §2 lists them, so that the bridge can be written and reviewed; it does not replace §1.
>
> The "Used by" columns of sections 1 and 3 cite `platform-<service>.yml` files that the
> monolith **no longer loads**. They remain because they say where each secret comes from and
> which ones must be revoked. The `*/server` and `system/jobs/kubernetes-tasks` modules that
> held them were removed in workstream C3 (2026-09-27): read them again with
> `git show 69f4023:backend/<path>`.

## 1. Secrets (Infisical `graal` → `/app`) — **the vault contract**

| Variable | Used by | Meaning | Infisical `/app` key |
|---|---|---|---|
| `KEYCLOAK_ADMIN_USERNAME` | `*/server/.../shared-auth.yml` (firewall, iam, system, tenant), `system/jobs/kubernetes-tasks/.../shared-auth.yml` | `admin-cli` account of the `master` realm (provisioning of tenant realms) | `KEYCLOAK_ADMIN_USERNAME` |
| `KEYCLOAK_ADMIN_PASSWORD` | same | Password of the account above | `KEYCLOAK_ADMIN_PASSWORD` |
| `KEYCLOAK_BILLING_API_CLIENT_SECRET` | `billing/server/.../shared-api.yml` | Secret of the billing service's confidential OIDC client | `KEYCLOAK_BILLING_API_CLIENT_SECRET` |
| `KEYCLOAK_CODE_API_CLIENT_SECRET` | `code/server/.../shared-api.yml` | same, code service | `KEYCLOAK_CODE_API_CLIENT_SECRET` |
| `KEYCLOAK_FIREWALL_API_CLIENT_SECRET` | `firewall/server/.../shared-api.yml` | same, firewall service | `KEYCLOAK_FIREWALL_API_CLIENT_SECRET` |
| `KEYCLOAK_IAM_API_CLIENT_SECRET` | `iam/server/.../shared-api.yml` | same, iam service | `KEYCLOAK_IAM_API_CLIENT_SECRET` |
| `KEYCLOAK_META_API_CLIENT_SECRET` | `meta/server/.../shared-api.yml` | same, meta service | `KEYCLOAK_META_API_CLIENT_SECRET` |
| `KEYCLOAK_NOTIFICATION_API_CLIENT_SECRET` | `notification/server/.../shared-api.yml` | same, notification service | `KEYCLOAK_NOTIFICATION_API_CLIENT_SECRET` |
| `KEYCLOAK_SUPPORT_API_CLIENT_SECRET` | `support/server/.../shared-api.yml` | same, support service | `KEYCLOAK_SUPPORT_API_CLIENT_SECRET` |
| `KEYCLOAK_SYSTEM_API_CLIENT_SECRET` | `system/server/.../shared-api.yml`; `wrapper-mlflow/.../shared-api.yml` until C6 (removed in e7e8cc32: the wrapper now calls `system` in memory, no longer through an authenticated Feign client) | same, system service | `KEYCLOAK_SYSTEM_API_CLIENT_SECRET` |
| `KEYCLOAK_KUBERNETES_TASKS_CLIENT_SECRET` | `system/jobs/kubernetes-tasks/.../kubernetes-tasks.yml` | OIDC client of the k8s maintenance job | `KEYCLOAK_KUBERNETES_TASKS_CLIENT_SECRET` |
| `KEYCLOAK_FEDERATED_CLIENT_ID` | `tenant/server/.../shared-auth.yml` | OIDC client for identity federation (customer SSO) | `KEYCLOAK_FEDERATED_CLIENT_ID` |
| `KEYCLOAK_FEDERATED_CLIENT_SECRET` | same | Secret of the federation client | `KEYCLOAK_FEDERATED_CLIENT_SECRET` |
| `WORKSPACE_SESSION_KEY` | `graal-defaults.yml` (`platform.workspace.proxy-cookie-secret`) → `WorkspaceKeys` (`WorkspaceProxyFilter` relay, `workspace.deployment.yaml.ftl` template) | Workspace key (ADR 0028): signed ticket and cookie, derived id of the tool. ≥ 16 bytes, 32 recommended (`openssl rand -base64 32`); absent: 501. Replaces `KEYCLOAK_PROXY_COOKIE_SECRET` (oauth2-proxy, removed) | `WORKSPACE_SESSION_KEY` |
| `S3_ADMIN_ACCESS_KEY_ID` | `system/server/.../shared-auth.yml`, `tenant/server/.../shared-auth.yml` | S3/MinIO administration account (creates the per-tenant buckets) | `S3_ADMIN_ACCESS_KEY_ID` |
| `S3_ADMIN_SECRET_ACCESS_KEY` | same | Secret of the account above | `S3_ADMIN_SECRET_ACCESS_KEY` |
| `S3_ACCESS_KEY_ID` | Liquibase seeds `tenant/extensions/jdbc-tenant-registry/.../init-data-tenant.csv`, `system/extensions/jdbc-job-storage/.../updates-0.2-data-infrastructure.csv`, `.../db.changelog-job-updates-1.0.xml` | S3 account of the demo data buckets (libraries, projects, eventlogs) | `S3_ACCESS_KEY_ID` |
| `S3_SECRET_ACCESS_KEY` | same | Secret of the account above | `S3_SECRET_ACCESS_KEY` |
| `GRAAL_SEED_USER_PASSWORD` | `iam/extensions/jdbc-iam-storage/.../init-data-user.csv` (`local`, `dev`, `beta`, `staging` contexts) | Single password of the demo accounts inserted by Liquibase | `GRAAL_SEED_USER_PASSWORD` |
| `SMTP_USERNAME` | `notification/server/.../platform-notification.yml`, `tenant/server/.../platform-tenant.yml`, `tenant/server/.../shared-auth.yml` | Outgoing SMTP account (Mailjet in the legacy code) | `SMTP_USERNAME` |
| `SMTP_PASSWORD` | same | SMTP password | `SMTP_PASSWORD` |
| `TEAMS_WEBHOOK_URL` | `notification/server/.../platform-notification.yml` | Teams webhook URL (the secret is in the URL path) | `TEAMS_WEBHOOK_URL` |
| `ALTCHA_HMAC_KEY` | `graal.support.altcha.hmac-key` ← `GRAAL_ALTCHA_HMAC_KEY` (`ChallengeManager`, SEC-8, 2026-10-06) | HMAC key that signs the ALTCHA challenges of tickets opened without an account (website contact form). **Replaces the `RECAPTCHA_API_KEY` / `RECAPTCHA_SITE_KEY` pair** (Google reCAPTCHA removed: no third-party service left). ≥ 32 characters (`openssl rand -hex 32`), otherwise refuses to start; rotatable (only the challenges in flight, 10 min, become invalid). Listed in the chart's `api.requiredSecretKeys` | `ALTCHA_HMAC_KEY` |
| `STRIPE_SECRET_KEY` | `graal.billing.stripe.secret-key` ← `GRAAL_STRIPE_SECRET_KEY` (`StripeConfigured`, L01, 2026-10-10, ADR 0036) | Stripe secret key (`sk_live_…`). **OPTIONAL**: if absent (or `<no value>`), the payment provider is the manual provider (declared SEPA mandate, bank transfer) and nothing talks to Stripe. `optional: true` in `api.secretEnv` | `STRIPE_SECRET_KEY` |
| `STRIPE_WEBHOOK_SECRET` | `graal.billing.stripe.webhook-secret` ← `GRAAL_STRIPE_WEBHOOK_SECRET` | Signing secret of Stripe webhooks (`whsec_…`): without it, every `POST /stripe/webhook` is rejected (400) when Stripe is configured. Optional, like the key | `STRIPE_WEBHOOK_SECRET` |
| `SIGNUP_INVITATION_SECRET` | `graal.support.signup.invitation-secret` ← `GRAAL_SIGNUP_INVITATION_SECRET` (`SignupGate`, D9, 2026-11-15) | HMAC key that signs sign-up invitation links (`POST /signup-invitations`, reserved for the platform administrator). Without it: sign-up CLOSED (no valid invitation) and issuance returns 501. ≥ 32 characters (`openssl rand -hex 32`), otherwise refuses to start; rotatable (outstanding invitations become invalid). Optional at startup (`optional`) | `SIGNUP_INVITATION_SECRET` |
| `BILLING_SIGNING_KEYSTORE` | `graal.billing.signing.keystore` ← `GRAAL_BILLING_SIGNING_KEYSTORE` (`InvoiceSigningKeys`, L01 wave 2, ADR 0038) | The key that signs PDF invoices (PAdES): a **base64** PKCS#12 — with the certificate of a qualified authority if the operator wants a signature that counts as proof of identity. **OPTIONAL**: if absent, graal generates a self-signed RSA 3072 key on first use and keeps it in `s_billing.signing_key`, private key sealed (ADR 0015). `optional: true` in `api.secretEnv` | `BILLING_SIGNING_KEYSTORE` |
| `BILLING_SIGNING_KEYSTORE_PASSWORD` | `graal.billing.signing.keystore-password` ← `GRAAL_BILLING_SIGNING_KEYSTORE_PASSWORD` | The password of the PKCS#12 above. Optional, like it | `BILLING_SIGNING_KEYSTORE_PASSWORD` |
| `VAULT_TOKEN` | `tenant/server/.../platform-tenant.yml` | Token of the legacy Vault (tenant metadata). See "open points" | `VAULT_TOKEN` |
| `LOKI_PASSWORD` | `tenant/server/.../platform-tenant.yml` (commented out), `system/extensions/jdbc-job-storage/.../local/updates-0.2-data-infrastructure.csv` | Password for pushing run logs to Loki | `LOKI_PASSWORD` |
| `VICTORIAMETRICS_PASSWORD` | `tenant/server/.../platform-tenant.yml` | VictoriaMetrics write password (run metrics) | `VICTORIAMETRICS_PASSWORD` |
| `STARBURST_DOCKERCONFIG` | `system/server/.../platform-system.yml` (`starburst.docker-config-json`) | `dockerconfigjson` **already base64-encoded** for `harbor.starburstdata.net` | `STARBURST_DOCKERCONFIG` |
| `STARBURST_REGISTRY_USERNAME` | `system/server/.../platform-system.yml` → `KubernetesDataWarehouseSchedulerAdapter` → `starburst.config.yaml.ftl` | Pull account of the Starburst registry (DWH Helm values) | `STARBURST_REGISTRY_USERNAME` |
| `STARBURST_REGISTRY_PASSWORD` | same | Password of the account above | `STARBURST_REGISTRY_PASSWORD` |
| `MLFLOW_S3_ACCESS_KEY_ID` | `deploy/graal/templates/mlflow.yaml` (**MLflow** pod, not graal-api), set as `AWS_ACCESS_KEY_ID` | S3 (RGW) account **dedicated** to the MLflow artifact bucket (`mlflow.artifacts.bucket`). Required only when `mlflow.enabled`; checked by the MLflow pod's `preflight-secrets` | `MLFLOW_S3_ACCESS_KEY_ID` |
| `MLFLOW_S3_SECRET_ACCESS_KEY` | same, set as `AWS_SECRET_ACCESS_KEY` | Secret of the account above | `MLFLOW_S3_SECRET_ACCESS_KEY` |
| `HARBOR_PULL_DOCKERCONFIG` | `system/server/.../platform-system.yml` (`platform.docker-config-json`) | `dockerconfigjson` **as raw JSON** (not base64) of the pull account for runtime images. Replaces the legacy Docker Hub PAT | `HARBOR_PULL_DOCKERCONFIG` |
| `PLATFORM_ADMIN_PASSWORD` | `deploy/graal` chart (`preflight-secrets` guard) | Password of the platform administration account in the `admin` realm (see `dev/keycloak/README.md`) | `PLATFORM_ADMIN_PASSWORD` |
| `GRAAL_SEED_CLIENT_SECRET` | same | Secret of the OIDC client used by the `admin` realm seed | `GRAAL_SEED_CLIENT_SECRET` |
| `GRAAL_INTERNAL_CLIENT_SECRET` | same | Secret of the OIDC client for internal calls of the `admin` realm | `GRAAL_INTERNAL_CLIENT_SECRET` |
| `GRAAL_SECRETS_SALT_KEY` | **S5: read** — `graal.secrets.salt-key`, `EncryptedMetadataTenantSecretStore` ([ADR 0015](../docs/adr/0015-tenant-secrets-are-encrypted-in-the-database.md)) | **Root key of the tenant vault. MANDATORY**: if absent, short (< 16) or equal to `<no value>`, `graal-api` refuses to start and names it. **Changed only by the rotation of ADR 0039 (next line)**: replaced on its own, everything sealed with it becomes unreadable. At least 32 characters (`openssl rand -hex 16`). **To be put back into the chart's `api.requiredSecretKeys`** (debt 6) | `GRAAL_SECRETS_SALT_KEY` |
| `GRAAL_SECRETS_PREVIOUS_SALT_KEYS` | **read since 2026-10-10** — `graal.secrets.previous-salt-keys` ([ADR 0039](../docs/adr/0039-the-tenant-vault-root-rotates-by-envelope.md)) | **Optional.** The PREVIOUS roots of the vault, comma-separated, for the duration of a rotation: the new one goes into `GRAAL_SECRETS_SALT_KEY`, the old one here; once `GET /secrets-rotation` returns `complete: true`, remove it. Same guard as the root (≥ 16 characters, never the `<no value>` sentinel) | — |
| `TRINO_JWT_KEY` | `deploy/graal` chart: Trino (file `/etc/trino-secrets/jwt.key`) **and** graal-api (`GRAAL_DATAWAREHOUSE_TRINO_JWT_KEY`, `optional`) — ADR 0020 §3, 2026-09-30 | HMAC key (HS256) of the tokens graal-api presents to the platform's Trino. **Base64**, at least 32 bytes: `openssl rand -base64 48`. Rotatable (Trino and the API restart, no sealed data) | `TRINO_JWT_KEY` |
| `TRINO_SHARED_SECRET` | `deploy/graal` chart: Trino (`internal-communication.shared-secret`) | Secret for internal coordinator ↔ worker traffic, required by Trino as soon as any authentication is active. `openssl rand -base64 48` | `TRINO_SHARED_SECRET` |
| `ICEBERG_RUN_TOKEN_KEY` | `deploy/graal` chart: graal-api ONLY (`GRAAL_ICEBERG_RUN_TOKEN_KEY`, `optional`) — ADR 0029, 2026-10-02 | HMAC-SHA256 key of the run tokens of the Iceberg REST facade. **At least 32 bytes** (`openssl rand -base64 48`): if shorter, graal-api refuses to start; if absent, no run gets the catalog. Rotatable: runs in progress lose the facade, nothing is sealed | `ICEBERG_RUN_TOKEN_KEY` |
| `YARN_BRIDGE_TOKEN_KEY` | `deploy/graal` chart: graal-api (`GRAAL_YARN_TOKEN_KEY`, `optional`) AND the `yarn-bridge` Deployment (same name, `optional`) — ADR 0054, 2026-10-10 | HMAC-SHA256 key of the YARN bridge tokens (issued by `GET /bridges/{id}`, verified by the bridge and by `/yarn/v1`). **At least 32 bytes** (`openssl rand -base64 48`): if shorter, graal-api and the bridge refuse to start; if absent, no token is issued and the bridge rejects every call. Rotatable: tokens already handed out stop being valid | `YARN_BRIDGE_TOKEN_KEY` |
| `RUNTIME_PRIVATE_PULL_USERNAME` | `deploy/graal` chart: graal-api ONLY (`GRAAL_RUNTIME_PRIVATE_PULL_USERNAME`, `optional`) — 2026-10-24 | **Optional.** **Read-only** Harbor robot account on the private project of runtime images (`api.runtimePrivateImagePrefix`, for example `graal-runtime-gpu`, robot `graal-runtime-gpu-puller`), in the `robot$…` format. Handed out per run in `<key>-pull`, never left permanently in `graal-run`. If absent while the prefix is set: a run on a private image answers 501 `runtime-image/private-pull` | Harbor robot account (operator's vault) |
| `RUNTIME_PRIVATE_PULL_PASSWORD` | same (`GRAAL_RUNTIME_PRIVATE_PULL_PASSWORD`) | Secret of the robot account above. Rotatable: subsequent runs pick up the new value when graal-api restarts | same |
| `STARBURST_PULL_USERNAME` | `deploy/graal` chart: graal-api ONLY (`GRAAL_DATAWAREHOUSE_STARBURST_PULL_USERNAME`, `optional`) — ADR 0100, follow-ups (2026-10-30) | **Optional.** Harbor robot account `robot$graal-starburst-puller`, **read-only** on the single PRIVATE project `starburst-proxy` (proxy of the Starburst registry). From it graal-api creates `dw-<sig40(datawarehouse_id)>-pull` (`kubernetes.io/dockerconfigjson`, owned by the coordinator Deployment) in the CUSTOMER's namespace, only for an image under `registry.example.com/starburst-proxy/`. If absent while the image is under that prefix: `starburst` answers 501 `datawarehouse.starburst` | Harbor robot account (set by infra) |
| `STARBURST_PULL_PASSWORD` | same (`GRAAL_DATAWAREHOUSE_STARBURST_PULL_PASSWORD`) | Secret of the robot account above. Rotatable: engines created after graal-api restarts pick up the new value (an existing engine keeps its pull Secret) | same |
| `STARBURST_LICENCE` | `deploy/graal` chart: graal-api ONLY, mounted as a FILE (`/etc/graal/starburst/starburstdata.license` → `GRAAL_DATAWAREHOUSE_STARBURST_LICENCE_FILE`, `optional` volume, only if `api.starburst.enabled`) — 2026-10-30 | **Optional.** The operator's Starburst Enterprise license file (signed JSON), copied by graal-api into the engine's Secret. Absent or empty: `starburst` stays at 501. graal-api does not read its date: an **expired** license (the one in the dev vault has been since 2024-10-22) is not rejected by graal; SEP itself then refuses its licensed features | — |
| `EDGE_SIGNING_KEY` | `deploy/graal` chart: graal-api ONLY (`GRAAL_EDGE_SIGNING_KEY`, `optional`) — ADR 0085, lot E1 (2026-10-19); chart wiring in lot E3 | PLATFORM private key that signs edge commands (PEM EC **P-256**, PKCS#8 or SEC1: `openssl ecparam -name prime256v1 -genkey -noout \| openssl pkcs8 -topk8 -nocrypt`). Absent or unreadable: agent mode is turned off and says so at startup (never a refusal to start). Rotation: the new one here, the OLD **public** key in `GRAAL_EDGE_PREVIOUS_PUBLIC_KEYS` as long as it signs commands that have not expired (24 h) | `EDGE_SIGNING_KEY` |
| `EDGE_ENDORSING_KEY` | `deploy/graal` chart: graal-api ONLY (`GRAAL_EDGE_ENDORSING_KEY`, `optional`) — edge protocol v1 §3.1 (security review, 2026-10-19) | **Optional.** During a rotation, the OLD platform private key (PEM EC **P-256**): it signs **only** the list served by `GET /api/v1/edge/keys` (endorsement, which devices enrolled before the rotation verify with the key they already approve), **never a command**. Absent: the current key signs the list. Unreadable: ignored, ERROR log. Remove it once all devices have moved to the new key | `EDGE_ENDORSING_KEY` |
| `EDGE_BROKER_PASSWORD` | `deploy/graal` chart: graal-api (`GRAAL_EDGE_BROKER_PASSWORD`, `optional`) and the RabbitMQ broker (internal user) — ADR 0085, lot E3 | Password of graal-api's **internal** AMQP account on the broker (`GRAAL_EDGE_BROKER_USERNAME`, default `graal-api`), never delegated to the HTTP hook. `openssl rand -base64 32` | `EDGE_BROKER_PASSWORD` |
| `TRINO_S3_ACCESS_KEY_ID` | `deploy/graal` chart: Trino (`s3.aws-access-key` of the Iceberg catalog) | RGW user **dedicated** to the bucket of the Iceberg tables (`trino.catalog.warehouse`, default `graal-iceberg`) — not the S3 administration account | `TRINO_S3_ACCESS_KEY_ID` |
| `TRINO_S3_SECRET_ACCESS_KEY` | same | Secret of the account above | `TRINO_S3_SECRET_ACCESS_KEY` |
| `STORAGE_STS_ACCESS_KEY_ID` | `deploy/graal` chart: graal-api ONLY (`GRAAL_STORAGE_STS_ACCESS_KEY`, `optional`, rendered only if `api.s3.sts.enabled`) — [ADR 0101](../docs/adr/0101-temporary-run-credentials-through-sts.md), 2026-11-01 | **Optional as long as STS is off.** **Dedicated** RGW user `graal-sts`, with no bucket or permission of its own, the ONLY principal the `graal-run` role trusts: graal-api performs `AssumeRole` with it for each run that reads a library or a hadoop staging. Enabled without it: graal-api refuses to start and names it. Rotatable (`radosgw-admin key create`/`rm`): credentials already issued stay valid until they expire | — |
| `STORAGE_STS_SECRET_ACCESS_KEY` | same (`GRAAL_STORAGE_STS_SECRET_KEY`) | Secret of the account above | — |
| `ICEBERG_CATALOG_SIGNING_KEY` | `deploy/graal` chart: graal-api ONLY (`GRAAL_ICEBERG_CATALOG_SIGNING_KEY`, `optional`, set when `polaris.enabled`) — [ADR 0087](../docs/adr/0087-iceberg-catalog-polaris-rather-than-lakekeeper.md), ADR 0084 §2 | **ES256 (EC P-256)** key of the internal OIDC issuer that Polaris trusts (graal-api administers Polaris as `root` with it: no Polaris secret exists). PEM PKCS#8 **base64-encoded on a single line**: `openssl genpkey -algorithm EC -pkeyopt ec_paramgen_curve:P-256 \| base64 -w0`. Not P-256 or unreadable: graal-api refuses to start; absent: the issuer answers 501 and nothing is projected. Rotatable: issued tokens (10 min) stop being valid, Polaris re-reads the JWKS | `ICEBERG_CATALOG_SIGNING_KEY` |
| `ICEBERG_CATALOG_PREVIOUS_SIGNING_KEY` | `deploy/graal` chart: graal-api ONLY (`GRAAL_ICEBERG_CATALOG_PREVIOUS_SIGNING_KEY`, `optional`) — ADR 0084, security review of lot 1, 2026-10-20 | Rotation of the issuer key: the OLD value of `ICEBERG_CATALOG_SIGNING_KEY`, set while the new one takes its place; its public part stays in the JWKS (never used to sign) until its tokens (10 min) expire, then it is removed. Absent: no previous key | `ICEBERG_CATALOG_PREVIOUS_SIGNING_KEY` |
| `POLARIS_TRINO_CLIENT_SECRET` | `deploy/graal` chart: graal-api (`GRAAL_ICEBERG_TRINO_CLIENT_SECRET`, `optional`) AND Trino in `trino.catalog.type: rest` mode (OAuth2 credential of the catalog, guarded) | Secret of the `trino-catalog` technical client (Trino's catalog on Polaris, ADR 0087). `openssl rand -hex 32` | `POLARIS_TRINO_CLIENT_SECRET` |
| `POLARIS_S3_ACCESS_KEY_ID` | `deploy/graal` chart: Polaris (`AWS_ACCESS_KEY_ID`, checked by its `preflight-secrets`) AND graal-api (`GRAAL_ICEBERG_POLARIS_S3_ACCESS_KEY`, `optional`: reads the tables' metadata and, through the same STS role, erases the files of dropped tables (ADR 0117) and of deleted organizations; sets the bucket policy when `TRINO_S3_*` is absent) | RGW account with which Polaris performs AssumeRole to vend table-scoped credentials (ADR 0087); the bucket's STS role must trust it | `POLARIS_S3_ACCESS_KEY_ID` |
| `POLARIS_S3_SECRET_ACCESS_KEY` | same (`AWS_SECRET_ACCESS_KEY`, `GRAAL_ICEBERG_POLARIS_S3_SECRET_KEY`) | Secret of the account above | `POLARIS_S3_SECRET_ACCESS_KEY` |

### `POSTGRES_PASSWORD`: do not create it in Infisical

**Fixed in S1.** S0 put `POSTGRES_PASSWORD` in Infisical `/app`, just like the
30 other keys. That was inherited from the legacy code, where the database was configured by hand. It is wrong on
the paved road, and creating it anyway produces nothing visible — only a dead key and the
belief that the database is configured.

The database is a `postgresql` CR of the Zalando operator: **the operator generates** each role's
password and writes it into a Secret that it names itself
(`<user>.<cluster>.credentials.postgresql.acid.zalan.do`). The chart mounts it through `secretKeyRef`
in the container's `env:` (`graal.postgresEnv` helper), and **`env:` takes precedence over `envFrom:`**: an
Infisical value would be silently ignored. Two sources of truth for the same secret, one of them
ignored, means a rotation that breaks the application with nothing linking it to its cause.

The same goes for Keycloak (`KC_DB_USERNAME`, `KC_DB_PASSWORD`).

Decision: [`../docs/adr/0003-the-postgresql-password-comes-from-the-operator.md`](../docs/adr/0003-the-postgresql-password-comes-from-the-operator.md).
Known trade-off: a password rotation requires a manual restart of the pods —
the `secrets.infisical.com/auto-reload` annotation only follows Infisical secrets.

### The chart's `preflight-secrets` guard

The `deploy/graal` chart carries a `preflight-secrets` initContainer that fails **naming the missing
key**, instead of letting a `<no value>` reach the application
([`../docs/adr/0005-guard-against-no-value-secrets.md`](../docs/adr/0005-guard-against-no-value-secrets.md)).
It carries a list of 7 critical keys.

**This file and that list must be kept in step**: adding or removing a
critical variable on the backend side without touching the guard brings back the very `<no value>` it exists
to prevent.

### Naming deviations to settle (SECRETS-NAMING.md)

| Name kept | Deviation | Proposal |
|---|---|---|
| `S3_ACCESS_KEY_ID`, `S3_SECRET_ACCESS_KEY`, `S3_ADMIN_*` | `ACCESS_KEY_ID` / `SECRET_ACCESS_KEY` are not in the fixed TYPE vocabulary | Add both TYPEs to `SECRETS-NAMING.md` (it is the AWS/S3 SDK convention, already cited as an example in the document) — **action for Vincent** on the infra worktree |

## 2. What the application reads (S3) — **the other end of the bridge**

> **What this section is for.** Deploying the platform on k3d measured the gap: out of the
> **22 keys** of the chart's ConfigMap, **4** were read by the application; out of the **7** of the
> `preflight-secrets` guard, **1**; out of the **2** `env:` keys, **0**. The chart followed §1, which describes
> the vault; the application, however, reads names prefixed `GRAAL_`. **Decision: the chart aligns
> with the application** ([ADR 0013](../docs/adr/0013-the-chart-follows-the-application.md)) — and
> for it to do so, the list of names on the application side has to exist somewhere and
> be accurate. Here it is.
>
> It **does not replace §1**: an Infisical key keeps its name in the vault, and it is the chart
> that presents it to the application under the name the application expects.
>
> **There are only two configuration sources**: `app/src/main/resources/application.yml` and
> `graal-defaults.yml`, plus the environment (`feign-loopback.yml`, the third, disappeared at C6).
> Any variable that appears in neither of the two is read by nobody.
>
> **A precedence trap, measured in the pod's log**: the actual order is
> `systemEnvironment > graal-defaults.yml > feign-loopback.yml > application.yml` (the third one
> disappeared at C6; the rule applies to the two that remain). A file
> **imported** by `spring.config.import` therefore takes precedence over the one importing it. `graal-defaults.yml`
> carried `spring.mail.helo` and `spring.mail.nameservers` with an **empty** default: it overwrote the
> sensible defaults of `application.yml` and `MailUtils` ended up with no DNS resolver. Fixed — and
> the rule is written in the file: never declare in `graal-defaults.yml` a key
> that `application.yml` also declares.

### 2.1 Database

| Variable | Default | Meaning |
|---|---|---|
| `GRAAL_DB_HOST` | `localhost` | PostgreSQL host |
| `GRAAL_DB_PORT` | `5432` | Port |
| `GRAAL_DB_NAME` | `graal` | Database |
| `GRAAL_DB_USERNAME` | `graal` | Role |
| `GRAAL_DB_PASSWORD` | *(empty)* | Password — **comes from the Zalando operator**, never from Infisical (see the dedicated section above) |
| `GRAAL_DB_SSL_MODE` | `prefer` | **A Zalando database rejects any cleartext connection** (Spilo writes `hostnossl all all all reject`). `prefer` negotiates TLS when the server offers it and falls back to cleartext otherwise: the only setting that works both against Spilo and against the bare Postgres of `dev/compose.yaml`. Set `require` where the database is managed |
| `GRAAL_DB_POOL_MAX_ACQUIRE_TIME` | `5s` | Maximum wait for a connection from the R2DBC pool; beyond that, **503 `DATABASE_BUSY`** (2026-10-03: there had been **no pool** until then) |
| `GRAAL_DB_POOL_MAX_CREATE_CONNECTION_TIME` | `10s` | Opening a connection (TLS included) |
| `GRAAL_DB_POOL_MAX_VALIDATION_TIME` | `2s` | Validating a connection on borrow |
| `GRAAL_DB_LOCK_TIMEOUT` | `5s` | `lock_timeout` of R2DBC sessions: a query waiting on a lock (migration, `VACUUM FULL`) fails with **503 `DATABASE_BUSY`** instead of waiting indefinitely |
| `GRAAL_DB_STATEMENT_TIMEOUT` | `30s` | `statement_timeout` of R2DBC sessions: beyond it, **504 `DATABASE_TIMEOUT`**. Does not apply to Liquibase or `ReplicaBus` (JDBC) |
| `GRAAL_R2DBC_URL` | composed from the five above | Full override of the R2DBC URL |
| `GRAAL_JDBC_URL` | *(empty → derived from the R2DBC URL)* | JDBC URL for migrations. `sslMode` becomes `sslmode` there: pgjdbc only reads the lowercase form |

### 2.2 Migrations

| Variable | Default | Meaning |
|---|---|---|
| `GRAAL_LIQUIBASE_ENABLED` | `true` | Runs the 9 changelogs at startup (`graal.systems.app.liquibase`). `spring.liquibase.enabled` stays `false` **on purpose**: Boot can only build ONE `SpringLiquibase`, and graal has nine |
| `GRAAL_LIQUIBASE_CONTEXTS` | `graal` | Seed context. The legacy contexts cannot be used (`backend/SECURITY.md` §4) |
| `GRAAL_LIQUIBASE_SKIP_WHEN_UNCHANGED` | `true` | Liquibase is not launched if the database has already run exactly these changelogs to completion (SHA-256 fingerprint in `s_system.migration_fingerprint`, written after success; saves 3 to 5 s per startup). `false` for one startup to replay everything after editing the database by hand ([ADR 0103](../docs/adr/0103-fast-startup-jdk-aot-cache-before-graalvm-native.md)) |
| `GRAAL_PERSONAL_TOKENS_ENABLED` | `false` | Personal tokens ([ADR 0138](../docs/adr/0138-personal-tokens-open-one-door-each.md)): a person creates a password reserved to the SQL connection. Off: the routes answer 501 and no token is accepted |
| `GRAAL_PERSONAL_TOKENS_MAX_LIFETIME` | `P90D` | Longest lifetime a token can be given, ISO-8601, at least one day (the API refuses to start otherwise) |
| `GRAAL_PERSONAL_TOKENS_MAX_PER_USER` | `10` | Usable tokens (neither expired nor revoked) one person can hold |
| `GRAAL_MODULES_REMOVED` | empty | Add-on modules removed on purpose ([ADR 0130](../docs/adr/0130-add-on-modules-next-to-the-platform.md)), comma-separated identifiers, for ONE startup. The database remembers the modules it has run with (`s_system.platform_module`): when one that restricts access to data is missing from the image, `graal-api` refuses to start rather than lift the restriction silently |
| `S3_ACCESS_KEY_ID`, `S3_SECRET_ACCESS_KEY`, `GRAAL_SEED_USER_PASSWORD`, `LOKI_PASSWORD` | *(empty)* | **Changelog parameters**, not application variables: they are the `${…}` cited by the legacy changelogs. Without the `GRAAL_` prefix **on purpose** — the name has to be the one written in the changelog. The `graal` context needs none of them |

### 2.3 Keycloak

| Variable | Default | Meaning |
|---|---|---|
| `GRAAL_KEYCLOAK_URL` (or `KEYCLOAK_AUTH_ENDPOINT`) | *(empty)* | **Public** origin of Keycloak. The expected `iss` is `<origin>/realms/<realm>` |
| `GRAAL_KEYCLOAK_ISSUERS` | `${GRAAL_KEYCLOAK_URL}` | CSV of the origins accepted as issuer |
| `GRAAL_KEYCLOAK_AUTH_ENDPOINT_INTERNAL` | *(empty)* | Internal origin (as seen from a pod) |
| `GRAAL_KEYCLOAK_JWKS_ENDPOINT` | `${GRAAL_KEYCLOAK_AUTH_ENDPOINT_INTERNAL}` | Where to **download** the public keys. Does **not** change the accepted issuer |
| `GRAAL_KEYCLOAK_ADMIN_REALM` | `master` | Provisioning realm |
| `GRAAL_KEYCLOAK_ADMIN_CLIENT_ID` | `admin-cli` | Legacy path (`password` grant) |
| `GRAAL_KEYCLOAK_ADMIN_USERNAME`, `GRAAL_KEYCLOAK_ADMIN_PASSWORD` | *(empty)* | Provisioning account. **Secrets** |
| `GRAAL_KEYCLOAK_UI_CLIENT_ID` | *(empty)* | `graal-ui` |
| `GRAAL_KEYCLOAK_UI_REDIRECT_URIS` | *(empty → `*`, with a WARN)* | CSV of the console URLs (the application host, then its aliases, `api.ingress.aliases`): set on `graal-ui` when a tenant realm is created, and ADDED (`/*` redirect, web origin, explicit post-logout redirect; never removed) to all existing realms by `KeycloakRealmSync` (ADR 0128) |
| `GRAAL_KEYCLOAK_UI_DIRECT_ACCESS_GRANTS` | `false` | `password` grant (ROPC) on the **public** client |
| `GRAAL_KEYCLOAK_PROXY_CLIENT_ID` | *(empty)* | `proxy` (oauth2-proxy of the workspaces) |
| `GRAAL_KEYCLOAK_AGENT_CLIENT_ID` | `graal-agent` | Each tenant's "graal application" — the identity of MCP agents |
| `GRAAL_KEYCLOAK_LOGIN_THEME`, `GRAAL_KEYCLOAK_EMAIL_THEME` | `keycloak` | **S5.** Themes set on each tenant realm. The legacy code hardcoded `clarity`, absent from Keycloak 26: the page still renders with the native theme, but Keycloak logs `ERROR … Failed to find LOGIN theme clarity` on **every** request (measured). `graal` when the `web/tools/keycloak-theme` theme is mounted |
| `GRAAL_KEYCLOAK_FEDERATED_CLIENT_ID`, `GRAAL_KEYCLOAK_FEDERATED_CLIENT_SECRET` | *(empty)* | `graal-broker`. **Secret** |
| `GRAAL_ADMIN_REALM` | `graal-admin` | Used only to compose `internal.access-token-uri` by default |
| `GRAAL_RBAC_ADMIN_REALM_ROLE` | `platform-admin` | Realm role required on **machine** tokens of the platform realm |

### 2.4 Services and miscellaneous

| Variable | Default | Meaning |
|---|---|---|
| `GRAAL_API_PORT` | `8080` | Listening port of the API (`server.port`) |
| `GRAAL_MANAGEMENT_PORT` | *(empty)*; `8081` in the image and the chart | Actuator port (`management.server.port`: health, info, prometheus). Empty = same port as the API (local loop). The image (`ENV` of the Dockerfile) and the chart (`api.managementPort`) set `8081`: probes and VMPodScrape go there, no public route; on the API port, `/actuator/**` answers 401. Empty default rather than `8080`: otherwise a `--server.port=0` would open a second server on 8080 |
| `GRAAL_API_DOCS_PUBLIC` | `false` | **D3 (2026-10-27).** `graal.system.api-docs.public`: `true` = the contract of the interactive documentation (`GET /api/v1/docs/openapi.json`) can be read WITHOUT a token. The `/api/v1/docs` page and its files are public in all cases. The chart emits it only if `api.docs.public: true` |
| `GRAAL_LOG_FORMAT` | `plain` | Log format (`graal.logging.format`, `LoggingEnvironmentPostProcessor`): `plain` (text, local loop), `ecs`, `logstash` or `gelf` (one JSON line per event, MDC included: `traceId`, `tenant_id`, `principal_type`, `principal_id`, `project_id`, `route`). Empty = `plain`; unknown = refuses to start. The chart sets `ecs` (`api.logging.format`) |
| `GRAAL_STORAGE_STS_ENABLED` | `false` | [ADR 0101](../docs/adr/0101-temporary-run-credentials-through-sts.md) (2026-11-01). `graal.storage.sts.enabled`: a run that reads a file library or the hadoop staging receives TEMPORARY credentials (AssumeRole, session policy limited to the objects it names, read-only) instead of the tenant's permanent keys. Chart: `api.s3.sts.enabled`. Enabled without `GRAAL_STORAGE_STS_ENDPOINT`, `_ACCESS_KEY` or `_SECRET_KEY`: refuses to start |
| `GRAAL_STORAGE_STS_ALLOW_UNTRUSTED` | `false` | ADR 0101. With STS enabled: an UNTRUSTED infrastructure receives these scoped credentials (libraries, staging) instead of an `INFRASTRUCTURE_NOT_TRUSTED` refusal. The keys of a BUCKET (low-code, SAS output) are still refused, and so is a device. Chart: `api.s3.sts.allowUntrusted` |
| `GRAAL_STORAGE_STS_ENDPOINT` | `GRAAL_S3_ENDPOINT_INTERNAL` | ADR 0101. The STS, which is the storage of the covered buckets: a bucket served elsewhere is refused (400 `RUN_STORAGE_CREDENTIALS_REFUSED`), never served with permanent keys. Chart: `api.s3.sts.endpoint` |
| `GRAAL_STORAGE_STS_REGION` | `GRAAL_S3_REGION`, otherwise `us-east-1` | ADR 0101. Signing region |
| `GRAAL_STORAGE_STS_ROLE_ARN` | *(empty)* | ADR 0101. The platform's SINGLE role on RGW (`arn:aws:iam:::role/graal-run`); empty on MinIO (caller's permissions ∩ session). Chart: `api.s3.sts.roleArn` |
| `GRAAL_STORAGE_STS_MAX_CONCURRENT` · `_RATE_PER_SECOND` · `_MAX_DURATION` · `_CIRCUIT_FAILURES` · `_CIRCUIT_OPEN` | `4` · `10` · `PT1H` · `5` · `PT30S` | ADR 0101. HARD caps on the load placed on the STS, per replica: concurrent calls, calls per second (beyond 5 s of waiting: 503 `RUN_STORAGE_CREDENTIALS_UNAVAILABLE` without a call), requested duration (≤ the role's `max_session_duration`), circuit breaker. Metric `graal.storage.sts.calls{outcome}` |
| `GRAAL_LOG_LEVEL` | *(empty)* | Root log level (`TRACE`…`ERROR`, `OFF`); empty = `INFO` from `application.yml`. Chart: `api.logging.level` |
| `GRAAL_DATAWAREHOUSE_MANAGED_TRINO_IMAGE` | *(empty → 501; the chart sets `api.managedTrinoImage`, otherwise the image of its Trino)* | [ADR 0100](../docs/adr/0100-managed-warehouses-in-the-customer-namespace.md), lot 2 (2026-10-28): image of a DEDICATED Trino (`trino` with `infrastructure_id`) in the customer's namespace. PUBLIC Harbor project: no pull secret leaves for the customer's side (`graal/trino` is private: 401 anonymously, measured on 2026-10-28). Empty or outside `registry.example.com/`: 501 `datawarehouse.managed-image` |
| `GRAAL_DATAWAREHOUSE_MANAGED_IMAGES_POSTGRESQL` · `_MYSQL` · `_MARIADB` | *(empty → 501)* | DP-1 (2026-11-12; before that, an operator's Docker Hub proxy, hardcoded). Images of the MANAGED databases (ADR 0100, lot 1). Empty: 501 `datawarehouse.managed-image`, never Docker Hub by default. Chart: `api.managedDatabaseImages` |
| `GRAAL_DATAWAREHOUSE_MANAGED_IMAGE_REGISTRIES` | *(empty: no constraint)* | DP-1 (2026-11-12; before that, an operator's registry, hardcoded). Registries (prefixes, commas) from which the images of managed databases and dedicated engines MUST come — the mirror of the operator's admission rule, for an explicit 501 rather than a rejected pod. Chart: `api.managedImageRegistries` |
| `GRAAL_RUNTIME_IMAGE_<NAME>` | *(empty → 501 `runtime-image/<name>`)* | ADR 0016; DP-1 (2026-11-12: before that, images from an operator's registry by default). The job type → image table (`graal.runtime.images.*`). Chart: `api.runtimeImages`, references relative to `global.imageRegistry` |
| `GRAAL_RUNTIME_ALLOWED_REGISTRIES` | *(empty: none)* | R0.5; DP-1 (2026-11-12: before that, an operator's registry). Registries (prefixes, commas) from which a job's EXPLICIT `docker_image` may come; outside the list: 400 `IMAGE_REGISTRY_NOT_ALLOWED`. Chart: `api.allowedRegistries`, otherwise `<global.imageRegistry>/` |
| `GRAAL_RUNTIME_PUBLIC_IMAGE_PREFIX` | *(empty: no public project)* | ADR 0083 lot L1; DP-1. The PUBLIC project of runtime images: pulled without credentials, outside the tenant's image list, and the only one admitted by an edge site's default local policy. Chart: `<global.imageRegistry>/graal-runtime/` |
| `GRAAL_DATAWAREHOUSE_MANAGED_TRINO_VERSION` | `483` | ADR 0100, lot 2. DISPLAYED version of a dedicated Trino (that of the image) |
| `GRAAL_DATAWAREHOUSE_MANAGED_TRINO_MAX_WORKERS` | `4` | ADR 0100, lot 2. Cap on the `number_workers` of a dedicated Trino (0 = the coordinator executes); beyond it, 400 `DATAWAREHOUSE_INVALID` |
| `GRAAL_LAKE_ENGINE_DECISIONS` | `auto` | ADR 0133. `graal.lake.engine-decisions`: which dedicated Trino engines ask graal-api before each read of the lake. `auto`: those started while an add-on module governs the lake; `always`: every one. Any other value: refuses to start. A running engine changes at its next restart. Chart: `polaris.engineDecisions` |
| `GRAAL_LAKE_SQL_ENDPOINT_ENABLED`, `GRAAL_LAKE_SQL_ENDPOINT_HOST` | `false`, empty | ADR 0139. `graal.lake.sql-endpoint.*`: the SQL endpoint for BI tools and the host name that serves it (required when on). Limits: `…_MAX_RUNNING_PER_USER` (10), `…_MAX_RUNNING_PER_ORGANIZATION` (50), `…_MAX_DURATION` (PT1H), `…_IDLE_TIMEOUT` (PT5M), `…_AUTHENTICATION_CACHE` (PT30S, PT1M at most), `…_FAILED_ATTEMPTS_PER_MINUTE` (30). Chart: `sqlEndpoint` |
| `GRAAL_DATAWAREHOUSE_MANAGED_ENGINE_ROTATION_ENABLED` | `true` | [ADR 0113](../docs/adr/0113-the-tenant-trino-and-its-iceberg-catalog.md), follow-up 3 (2026-11-10). `POST /datawarehouses/{id}/rotate`: secrets of a RUNNING dedicated Trino (Polaris secret, `graal_writer`, `graal_reader`) rotated, Secret rewritten, engine restarted. `false`: 501 `datawarehouse.engine-rotation` (rotation on `start` of a stopped engine remains). The chart does not set it |
| `GRAAL_DATAWAREHOUSE_MANAGED_STORAGE_RECONCILIATION_INTERVAL` | `PT1M` | [ADR 0113](../docs/adr/0113-the-tenant-trino-and-its-iceberg-catalog.md), follow-up 4 (2026-12-25). How often the leader resolves the name of the object storage again and opens the network rules of the running dedicated Trino engines to the addresses it gives. `0`: only when an engine is created or started. The chart does not set it |
| `GRAAL_KERBEROS_KDC_IMAGE` | *(empty → 501)* | ADR 0114, lot KG1 (2026-11-08). Image of a tenant's managed Kerberos KDC (`runtime-images/kdc`, SHA published by CI). Empty: `/kerberos/kdc` and `kerberos_managed` connections answer 501 `kerberos.kdc`. Chart: `api.kerberosKdc.image` |
| `GRAAL_DATASTORE_QDRANT_IMAGE` | *(empty — DP-1; chart: `api.datastoreImages`)* | [ADR 0120](../docs/adr/0120-managed-data-stores-graph-vectors-search-and-replication.md), lot 3 (2026-11-14). Image of managed Qdrant stores (`POST /datastores`, `engine: qdrant`). Empty or outside `registry.example.com/`: 501 `datastore.qdrant`. The chart does not set it |
| `GRAAL_DATASTORE_QDRANT_P2P_TLS` | `true` | ADR 0120, lot 3. p2p between Qdrant peers over mutual TLS on the store's certificate. `false`: cleartext p2p (between members only, NetworkPolicy) |
| `GRAAL_DATASTORE_SCALE_DOWN_ENABLED` | `false` | ADR 0120 §3, execution flag (ADR 0107). `false`: a PATCH that lowers `replication.replicas` answers 501 `datastore.scale-down`; `true`: 501 `datastore.<engine>.scale-down` as long as no engine can drain (lot 9) |
| `GRAAL_DATASTORE_MAX_STORAGE` | `1Ti` | ADR 0120. Cap on the `storage_size` of a managed store (per replica), otherwise 400 `DATASTORE_INVALID` |
| `GRAAL_DATASTORE_OPENSEARCH_IMAGE` | *(empty — DP-1; chart: `api.datastoreImages`)* | ADR 0120, lot 6 (2026-11-14). Image of OpenSearch stores (always clustered, security plugin, transport and HTTP TLS, `node.store.allow_mmap: false`). Empty or outside the allowed registries (`GRAAL_DATAWAREHOUSE_MANAGED_IMAGE_REGISTRIES`): 501 `datastore.opensearch`. The chart does not set it. **To check on the nodes**: the bootstrap check `nofile ≥ 65535` (containerd's LimitNOFILE) |
| `GRAAL_DATASTORE_NEO4J_IMAGE` | *(empty — DP-1; chart: `api.datastoreImages`)* | ADR 0120, lot 7. Image of Neo4j **Community** (one replica, one account). Empty or outside the allowed registries (`GRAAL_DATAWAREHOUSE_MANAGED_IMAGE_REGISTRIES`): 501 `datastore.neo4j` (Enterprise included) |
| `GRAAL_DATASTORE_NEO4J_ENTERPRISE_IMAGE` | *(empty — DP-1; chart: `api.datastoreImages`)* | ADR 0120, lot 7. Image of Neo4j **Enterprise** (BYOL), served only if a license is attested for the tenant (`PUT /tenants/{id}/datastore-engines/neo4j`); without a license, empty or outside the allowed registries: 501 `datastore.neo4j-enterprise` |
| `GRAAL_DATASTORE_MILVUS_IMAGE` | *(empty — DP-1; chart: `api.datastoreImages`)* | ADR 0120, lot 8. Image of Milvus **standalone** (one replica). The pod runs as uid/gid 1000 with the SUPPLEMENTARY group 0 (the official image can only be read through it). Empty or outside the allowed registries (`GRAAL_DATAWAREHOUSE_MANAGED_IMAGE_REGISTRIES`): 501 `datastore.milvus` |
| `GRAAL_DATASTORE_ECPHORIA_IMAGE` | *(empty — DP-1; chart: `api.datastoreImages.ecphoria`)* | ADR 0120 and 0126, 2026-12-12. Image of Ecphoria (`search` family, uid 1000, REST on 8432 — over plain HTTP by default —, Raft group beyond one replica). **To be set by the operator**: an image whose version carries the document API, pinned by digest. Empty or outside the allowed registries (`GRAAL_DATAWAREHOUSE_MANAGED_IMAGE_REGISTRIES`): 501 `datastore.ecphoria` on creation, `available: false` in `GET /datastore-engines` — this is the default state, no image is pinned |
| `GRAAL_DATASTORE_ECPHORIA_TLS` | `false` *(chart: `api.datastoreEcphoria.tls`, emitted only when true)* | ADR 0126. False: the REST interface of an Ecphoria store is plain HTTP (`http://`). True: the StatefulSet of stores created **afterwards** mounts the store's self-signed certificate and sets `ECPHORIA_GATEWAY__TLS__CERT_PATH` and `ECPHORIA_GATEWAY__TLS__KEY_PATH`, probes and address switch to `https://`, a job binding receives `<P>_SSLROOTCERT`. Stores already created keep their address. Enable only with an Ecphoria image that serves this TLS: proven by template rendering only |
| `GRAAL_DATASTORE_SCALE_DOWN_TIMEOUT` | `PT10M` | ADR 0120, lot 9. Bounded wait for a member to drain, then for its pod to leave, during a scale-down. **Since lot 9**, `GRAAL_DATASTORE_SCALE_DOWN_ENABLED=true` DRAINS (Qdrant, OpenSearch, Neo4j Enterprise; 501 `datastore.<engine>.scale-down` for Milvus and Neo4j Community) — leave it `false` as long as `DataStoreEnginesK3dLiveTest` is not green |
| `GRAAL_KERBEROS_KDCPROXY_PUBLIC_URL` | `public.urls.console` | ADR 0114, lot KG2c (2026-11-09). Public **https** URL of graal-api that a workstation reaches: `proxy_url` of `me/client-config` and `kdc = <url>/api/v1/kerberos/kdcproxy/<proxy_id>` of the rendered `krb5.conf`. Not https: no `proxy_url`. The chart does not set it: the default (the console, same host) is enough on dev and prod |
| `GRAAL_KERBEROS_KDCPROXY_CONNECT_TIMEOUT` / `_TIMEOUT` / `_MAX_CONCURRENT` | `PT3S` / `PT10S` / `64` | Lot KG2c. TCP leg of the KKDCP relay to the KDC's Service: connection, whole exchange, exchanges in flight per replica (beyond that: 503 `KERBEROS_KDC_PROXY_BUSY`) |
| `GRAAL_KERBEROS_RATE_ME_PER_MINUTE` / `_PROXY_PER_CLIENT_PER_MINUTE` / `_PROXY_PER_USER_PER_MINUTE` / `_PROXY_PER_KDC_PER_MINUTE` / `_PROXY_GLOBAL_PER_MINUTE` | `30` / `60` / `60` / `600` / `3000` | Lot KG2c. Rates per minute and PER REPLICA (429 `KERBEROS_RATE_LIMITED`): `me/*` per (tenant, `sub`); the relay per address (`X-Real-IP`), per USER `proxy_id` (DK1 review, 2026-12-06: one `proxy_id` per user), per KDC (all its users together), for unknown `proxy_id` values. Second DK1 review (2026-12-07): an AS-REQ for another name through a user's `proxy_id` now counts only against the unknown ones |
| `GRAAL_KERBEROS_RATE_PROXY_PER_FORMER_KDC_KEY_PER_MINUTE` | `60` | Second DK1 review (2026-12-07). Rate per minute and per replica of a KDC's FORMER `proxy_id` (TGS-REQ only), counted per KDC OUTSIDE the `_PROXY_PER_KDC_PER_MINUTE` budget: a few addresses sending TGS-REQs with this key no longer exhaust the budget of the KDC's users |
| `GRAAL_KERBEROS_KDCPROXY_FORMER_KDC_KEY` | `deadline` | Second DK1 review (2026-12-07). `deadline`: a KDC's former `proxy_id` is relayed only until `s_system.kerberos_kdc.proxy_id_until` (timestamp of the `job-updates-2026-12-07-kerberos-dk1-revue-2` changelog, i.e. the deployment of this version, + 12 h; compared with PostgreSQL's clock), after which the leader sets it to NULL. `keep`: never removed — set it BEFORE the deadline to keep the KKDCP path of the Windows workstations of a trusted AD (GPO `KdcProxy`, ADR 0114 clarification of 2026-12-04); a removed key does not come back. Any other value: refuses to start |
| `GRAAL_KERBEROS_USER_RECONCILIATION_ENABLED` / `_INTERVAL` | `true` / `P1D` | Lot KG2c. Daily reconciliation, on the leader, of user principals with Keycloak: a user deleted from the realm is revoked |
| `GRAAL_KERBEROS_USER_SYNC_KDC_TIMEOUT` | `PT30S` | DK1 review (2026-12-06). Maximum duration of the pass over ONE KDC: beyond it, the pass is abandoned for that round (a blocked patch no longer stops the other tenants), its list stays "to be pushed" (`s_system.kerberos_kdc.principals_pending_since`) and the next round pushes it again |
| `GRAAL_KERBEROS_KDC_USER_MAX_LIFE` | `PT1H` (`PT8H` until 2026-12-07) | DK1 review (2026-12-06). MAXIMUM lifetime of a ticket of a USER principal (`-maxlife` of the image's `:sso` principals, `GRAAL_KDC_USER_MAXLIFE` variable of the Deployment, set only if it differs from 8 h, the image's default). From `PT5M` to `PT10H`, whole minutes, otherwise refuses to start. A TGT issued before a revocation stays usable until it expires (measured: ADR 0125): that is the real delay of a revocation. **Second review (2026-12-07): default 1 h** — each KDC receives the variable with the first patch following the upgrade (first `graal kinit`, `kerberos_managed` run or round that changes its list: a rollout without downtime); a user reruns `graal kinit` every hour (PKINIT; the CLI session, with 30 min of inactivity, will generally have expired: `graal login` first, device flow approved in the browser's SSO session); requires the KDC image that reads `GRAAL_KDC_USER_MAXLIFE` (an older one ignores it, 8 h). The chart does not set it |
| `GRAAL_KERBEROS_USER_SYNC_ENABLED` / `_INTERVAL` | `true` / `PT1M` | Lot DK1 (ADR 0125). Synchronization, on the leader, of user principals with the tenant's people: created in advance (if `sso_users`), revoked on SCIM deactivation or locking of the record, restored on reactivation, a single KDC patch per round. The interval bounds the revocation delay (plus the KDC rollout); `PT0S` or `false`: creation on the first certificate only |
| `GRAAL_KERBEROS_RUN_TICKET_LIFETIME` | *(empty: the KDC's lifetime)* | ADR 0114, lot K1 (2026-11-22). REQUESTED lifetime of a run's ticket (ISO-8601, ≥ 60 s), rendered as `ticket_lifetime` in the run's `krb5.conf`; the `krb5-renew` sidecar renews when one third remains, whatever the lifetime. Test bench setting (proof of renewal): the chart does not set it |
| `GRAAL_CONNECTIONS_ALLOWED_CIDRS` | *(empty: none)* | ADR 0071. PRIVATE ranges (commas) graal-api may reach itself, to test or inspect a data connection, an external warehouse or a declared Kerberos realm. Empty: every private address is refused. Loopback and link-local are never opened, even when listed. A range wider than those of the cluster's pods and services (`GRAAL_KERBEROS_CLUSTER_CIDRS`) opens what is around them and not them: `10.0.0.0/8` leaves `10.42.0.0/16` closed, `10.0.0.0/8,10.42.0.0/16` opens it. The chart has no value for it: `api.extraEnv` |
| `GRAAL_CONNECTIONS_TEST_IN_RUN_KERBEROS_TIMEOUT` | `PT55S` | ADR 0114, lot K4 (2026-11-25). Wait for the test of a KERBERIZED connection (`hdfs`, `hive-metastore`, `kafka`), which ALWAYS goes through an ephemeral run (pod, `kinit`, JVM client) whatever `GRAAL_CONNECTIONS_TEST_IN_RUN_ENABLED` says. Below the 60 s of the ingress NGINX controller; beyond it, `ok=false` with a fixed message, and the run finishes on its own. The chart does not set it |
| `GRAAL_ORPHAN_SWEEP_INTERVAL` / `_TARGET_TIMEOUT` / `_MIN_AGE` | `PT6H` / `PT60S` / `PT1H` | 2026-11-25 (`OrphanRunObjectsSweeper`, debt from lot K4). PERIODIC cleanup, on the leader, of the orphaned Kubernetes objects of EVERY tenant (those a `DELETE /jobs` had to leave on an unreachable target: objects of a job or run that the database no longer knows, scoped by `tenant_id`) — the path of the `clean-tenant` action, which remains. `PT0S` turns it off; `_TARGET_TIMEOUT` bounds each infrastructure or device (a silent target is named in the log and skipped; also applies to the action). `_MIN_AGE` (K4 security review, 2026-11-25): a younger object is never targeted, neither by the sweep nor by the action — a run's row is only visible when its transaction commits, AFTER its objects are created; floor 15 min (a lower value is raised, WARN). The periodic sweep ADDITIONALLY requires that a job or run be unknown on two successive passes of the same leader. The chart does not set them. K2/K4 review (2026-11-25, minor 2): age is measured against the OLDER of graal-api's time and the target apiserver's time (`Date` header of `GET /version`) — a lagging device apiserver no longer turns a run being created into an orphan; apiserver time unreadable: the target is skipped and named in the log; drift greater than `_MIN_AGE`/2: warning |
| `GRAAL_KERBEROS_CLUSTER_CIDRS` | *(empty: `10.42.0.0/16,10.43.0.0/16,2001:cafe:42::/56,2001:cafe:43::/112`)* | K2/K4 security review (2026-11-25, minor 4). The pod and service CIDRs of the run cluster. They are closed to every connection of graal-api, unless `GRAAL_CONNECTIONS_ALLOWED_CIDRS` lists a range written inside them. A DECLARED realm (`/kerberos/realms`) whose KDC RESOLVES into them is refused when the run is launched (400 `RUN_CONNECTION_INVALID`, hive catalog of a dedicated engine: `DATAWAREHOUSE_INVALID`) **even if `GRAAL_CONNECTIONS_ALLOWED_CIDRS` opens the range**. Default: those of k3s and RKE2 (dev and prod: kube-dns at `10.43.0.10`). Another cluster sets its own: Cilium with `cluster-pool` IPAM (upstream default `10.0.0.0/8`), kubeadm (services `10.96.0.0/12`), etc. — graal-api does not read them (its Role cannot see the nodes). `none`: none (an operator's action; the `kerberos-k0.sh --steps identities` test bench uses it, its Samba DC being a pod of the run cluster). A range that cannot be read stops the startup. Chart: `api.kerberos.clusterCidrs` |
| `GRAAL_DATAWAREHOUSE_MANAGED_ADOPTED_CLUSTER_ENABLED` | `false` | [ADR 0119](../docs/adr/0119-graal-adopts-an-existing-zalando-postgresql-cluster.md) (2026-11-14). Adoption of an existing Zalando PostgreSQL cluster: `POST /datawarehouses` (`engine: zalando`, `adopt`) and `POST /datawarehouses/{id}/promote`. `false`: 501 `datawarehouse.adopted-cluster`. Chart: `api.adoptedCluster.enabled` |
| `GRAAL_DATAWAREHOUSE_MANAGED_ZALANDO_OPERATOR_NAMESPACE` | `postgres-operator` | ADR 0119. Namespace of the Zalando operator, allowed inbound (8008, 5432) by the network policy of an adopted cluster. Not confirmed on dev and prod as of 2026-11-14. Chart: `api.adoptedCluster.operatorNamespace` |
| `GRAAL_DATAWAREHOUSE_MANAGED_ZALANDO_SPILO_IMAGE` | empty | ADR 0119 (2026-11-15). Spilo image of an adopted cluster (`spec.dockerImage`), that of the source. Empty: the operator's image, rejected by a "Harbor only" admission rule (CreateFailed measured on dev). Chart: `api.adoptedCluster.spiloImage` |
| `GRAAL_DATAWAREHOUSE_MANAGED_ZALANDO_DEFAULT_VERSION` | `18` | ADR 0119 (2026-12-16). PostgreSQL major version of an adopted cluster that has neither `adopt.source_version` nor a readable major version in `adopt.s3_wal_path` (`.../wal/17`), and TARGET of `POST /datawarehouses/{id}/upgrade` for a promoted adopted cluster. A standby replays its source's archive: its major version is the source's (given, otherwise read from the archive path; two contradicting major versions are rejected with a 400). The Spilo image above must ship the target's binaries (Spilo N: N-3 to N). Does NOT change an existing cluster. Chart: `api.adoptedCluster.defaultVersion` |
| `GRAAL_DATAWAREHOUSE_MANAGED_UPGRADE_JOB_DEADLINE_HOURS` · `_POLL_SECONDS` · `_FOLLOW_HOURS` | `12` · `10` · `14` | ADR 0100, "major upgrade" addendum (2026-12-16). Deadline of the Job that copies a managed PostgreSQL database; polling interval and duration of graal-api's tracking (past that duration, the upgrade continues on the cluster and a new `upgrade` call resumes tracking). The TARGET is the major version of `GRAAL_DATAWAREHOUSE_MANAGED_IMAGES_POSTGRESQL` |
| `GRAAL_DATAWAREHOUSE_STARBURST_IMAGE` | *(empty → 501)* | ADR 0100, lot 2 (debt 53). Starburst Enterprise image, through an allowed registry (`GRAAL_DATAWAREHOUSE_MANAGED_IMAGE_REGISTRIES`, never docker.io). Empty or outside the registries: `starburst` stays at 501 `datawarehouse.starburst` (reason in the log at startup) |
| `GRAAL_DATAWAREHOUSE_STARBURST_LICENCE_FILE` | *(empty → 501)* | ADR 0100, lot 2. PATH of a Starburst license file provided by the operator (mounted from a platform Secret, never in git or in a variable). Unreadable or empty: 501. **Secret** (the file) |
| `GRAAL_DATAWAREHOUSE_STARBURST_PULL_USERNAME` | *(empty)* | ADR 0100, follow-ups (2026-10-30). Robot account of the private project that relays the Starburst registry (vault `STARBURST_PULL_USERNAME`). Empty while the image is under `GRAAL_DATAWAREHOUSE_STARBURST_PULL_IMAGE_PREFIX`: 501. **Secret** |
| `GRAAL_DATAWAREHOUSE_STARBURST_PULL_IMAGE_PREFIX` | *(empty: never a pull Secret)* | DP-1 (2026-11-12; before that, an operator's prefix, hardcoded). The PRIVATE registry project under which the Starburst image requires the credentials below. Chart: `api.starburst.pullImagePrefix` |
| `GRAAL_DATAWAREHOUSE_STARBURST_PULL_PASSWORD` | *(empty)* | Secret of the robot account above (vault `STARBURST_PULL_PASSWORD`). **Secret** |
| `GRAAL_DATAWAREHOUSE_STARBURST_PULL_ALLOWED_USERNAMES` | `robot$graal-starburst-puller` | Review of #466. The allowed Starburst pull accounts (commas). Another account, or that of the private runtime images (`GRAAL_RUNTIME_PRIVATE_PULL_USERNAME`): 501, reported once at startup |
| `GRAAL_DATAWAREHOUSE_DRIVERS_DIR` | `/opt/graal/drivers` | ADR 0094: directory of the JDBC drivers provided by the OPERATOR, outside the image — IBM's DB2 driver (`jcc-*.jar`, IPLA license, not redistributed by graal). The top-level `*.jar` files are loaded on first use; restart graal-api after adding one. Absent or empty: a `db2` warehouse answers 501 `datawarehouse.driver.db2` |
| `GRAAL_LOWCODE_URL` | `http://localhost:8000` | Root of the low-code service, **without a path** (`etl.url` and `urls.code.url`) |
| `GRAAL_MLFLOW_URL` | *(empty)* | Root of the **internal** OSS MLflow server, without a path (`graal.mlflow.url`), reached only by the `/mlflow/<tenant>/<project>/**` proxy. Empty: the proxy answers 501 `feature_disabled` "mlflow" |
| `GRAAL_AI_PLATFORM_PROVIDER_URL` | *(empty)* | Base URL (with `/v1`) of the PLATFORM's model server, OpenAI-compatible (the chart's `llm` component, ADR 0080). Empty: no platform model, the gateway only serves the providers declared by a tenant |
| `GRAAL_AI_PLATFORM_PROVIDER_KIND` | `ollama` | Type of the platform server (`openai`, `ollama`, `vllm`, `llamacpp`, `tgi`): displayed, does not alter the call |
| `GRAAL_AI_PLATFORM_PROVIDER_API_KEY` | *(empty)* | Key of the platform upstream if it requires one (vLLM `--api-key`). Ollama has none. Secret: through Infisical if set |
| `GRAAL_AI_PLATFORM_CHAT_MODELS` · `GRAAL_AI_PLATFORM_EMBEDDING_MODELS` | *(empty)* · `nomic-embed-text` | Platform models exposed under their upstream names, comma-separated; the first of each list is the default |
| `GRAAL_AI_DEFAULT_DAILY_TOKEN_LIMIT` | `200000` | Token cap per project and per UTC day when no budget is written (`/llm/budgets/{projectId}`) |
| `GRAAL_AI_DEFAULT_MAX_TOKENS` · `GRAAL_AI_MAX_COMPLETION_TOKENS` | `512` · `4096` | `max_tokens` set when the caller gives none, and its cap |
| `GRAAL_AI_UPSTREAM_TIMEOUT` | `PT180S` | Response timeout of a model server (a small model on CPU takes tens of seconds) |
| `GRAAL_INTERNAL_CLIENT_ID` | `graal-api` | Client of the remaining loopback calls |
| `GRAAL_INTERNAL_CLIENT_SECRET` | *(empty)* | **Secret** |
| `GRAAL_INTERNAL_ACCESS_TOKEN_URI` | composed | Token endpoint of the loopback calls |
| `GRAAL_INGRESS_NAMESPACE` | *(empty)* | Namespace of the workspaces' ingress |
| `GRAAL_PLATFORM_DOCKER_CONFIG_JSON` | *(empty)* | `dockerconfigjson` **as raw JSON** of the pull account for runtime images. **Secret** |
| `GRAAL_PLATFORM_WORKSPACE_PROXY_COOKIE_SECRET` | *(empty)* | Workspace key (ADR 0028). **Secret** |
| `GRAAL_PLATFORM_WORKSPACE_DOMAIN` | *(empty)* | Domain of the workspaces: each one served on `<id>.<domain>` (ADR 0028). Empty: 501 |
| `GRAAL_PLATFORM_WORKSPACE_UPSTREAM` | `http://%s.%s.svc:8080` | Service of a workspace: `%s` = its name `ws-<sig40>` (`Utils.workspaceResourceName`), then the run namespace. Before 2026-10-03: `%s-workspace` with `sig40` alone, a name rejected by the apiserver when it started with a digit |
| `GRAAL_PLATFORM_IPS` | *(empty)* | Inherited from the legacy code. `GRAAL_PLATFORM_PORTS_YARN_IPC` was removed on 2026-10-29 along with the old bridge rendering (ADR 0105, H0) |
| `GRAAL_S3_ADMIN_ACCESS_ID`, `GRAAL_S3_ADMIN_ACCESS_SECRET`, `GRAAL_S3_ADMIN_TYPE` | *(empty)* | S3 administration account. **Secrets**. `GRAAL_S3_ADMIN_TYPE` chooses the adapter: `minio` (MinIO administration API; on SeaweedFS, documented fallback to the administration credentials) or `ceph` (RGW admin) |
| `GRAAL_TENANTS_REUSE_DELETED_IDS` | `false` | An organization's identifier is given once: `POST /tenants` refuses (409) the identifier of a deleted one. `true` for a development installation that deletes and recreates the same organization (`dev/seed`, set by `dev/compose.yaml`); a warning at start-up says what it opens |
| `GRAAL_S3_ENDPOINT_INTERNAL` | *(empty → `GRAAL_S3_ENDPOINT`)* | **S5. Required to create a tenant**: where `graal-api` and the pods reach the storage from (`platform.default.metadatas.*-blob-storage-endpoint-internal`). Local loop: `http://seaweedfs:8333`; k3d: `http://host.k3d.internal:8333`. Absent: `POST /tenants` → `TENANT_CONFIGURATION_ERROR`, named in the log |
| `GRAAL_S3_ENDPOINT` | *(empty → `GRAAL_S3_ENDPOINT_INTERNAL`)* | S5. The public URL of the storage, given to users (`*-blob-storage-endpoint`) |
| `GRAAL_S3_TYPE`, `GRAAL_S3_REGION`, `GRAAL_S3_PATH_STYLE_ACCESS`, `GRAAL_S3_SSL` | `s3`, `us-east-1`, `true`, `false` | S5. The other platform defaults set on each tenant (`*-blob-storage-type/-region/-path-style-access/-ssl`), read by the scheduler and the storage adapters |
| `GRAAL_SECRETS_SALT_KEY` | **none** | **S5. MANDATORY**, changed only by the rotation of [ADR 0039](../docs/adr/0039-the-tenant-vault-root-rotates-by-envelope.md) — see §1 and [ADR 0015](../docs/adr/0015-tenant-secrets-are-encrypted-in-the-database.md). The only placeholder of the application whose absence stops startup on purpose |
| `GRAAL_SECRETS_PREVIOUS_SALT_KEYS` | **empty** (no rotation in progress) | Optional, ADR 0039 — see §1 |
| `GRAAL_SECRETS_EXTERNAL_PROVIDERS` | `azure-key-vault,hashicorp-vault,aws-secrets-manager` | ADR 0095 (2026-10-27). The external vaults a tenant may designate (`PUT /secret-store`); any other: 501 `secret-store/<supplier>`. Empty: none |
| `GRAAL_SECRETS_EXTERNAL_AMBIENT_IDENTITY` | `false` | ADR 0095. True: a tenant may use the identity of the graal-api pod (Azure managed identity, AWS default chain). **Only on a single-tenant customer installation**: on a shared platform, it would lend the platform's permissions. False: 501 `secret-store/ambient-identity` |
| `GRAAL_SECRETS_EXTERNAL_TIMEOUT` | `PT20S` | ADR 0095. Bound on each call to the external vault; beyond it, 502 `SECRET_STORE_UNAVAILABLE` |
| `GRAAL_ALTCHA_HMAC_KEY` | *(empty → 501 `altcha`)* | SEC-8 (2026-10-06). Key of the ALTCHA challenge for tickets without an account, mapped from the vault's `ALTCHA_HMAC_KEY` (§1). Empty: `GET /tickets/challenge` → 501 and no ticket without an account; < 32 characters: refuses to start |
| `GRAAL_ALTCHA_MAX_NUMBER`, `GRAAL_ALTCHA_EXPIRES` | `100000`, `10m` | Cost of the work asked of the browser, and validity period of a challenge (single use, `s_system.single_use` registry) |
| `GRAAL_STARBURST_*` | *(empty)* | Keys inherited from the legacy Starburst DWH (`graal-defaults.yml`), read only by the legacy branch of `KubernetesDataWarehouseSchedulerAdapter`, which answers 501 before using them: Starburst goes through `GRAAL_DATAWAREHOUSE_STARBURST_IMAGE` and `…_LICENCE_FILE` (ADR 0100, lot 2) |
| `GRAAL_CANALS_TEAMS_WEBHOOK` | *(empty)* | Teams webhook. **Secret** (the secret is in the URL path) |
| `GRAAL_BILLING_MODE` | `self-hosted` | [ADR 0089](../docs/adr/0089-usage-billing-in-saas-vcpu-subscription-on-premises.md). The billing model: `self-hosted` (installation at the customer's: internal chargeback; the vendor's invoice entries, payments, payment methods and Stripe answer 501 `billing.editor-invoicing`) or `saas` (graal.systems: usage-based billing, automatic monthly invoices). Any other value stops startup; empty means `self-hosted`. Chart value (`billing.mode`, `saas` in `values-dev.yaml` and `values-prod.yaml`) |
| `GRAAL_BILLING_INVOICES_AUTO_ENABLED` | `true` | ADR 0089. In `saas` only: on the 1st (from 2 a.m. UTC, `graal.billing.invoices.auto.delay`), the leader replica issues the invoice for the closed month to each subscribed tenant. `false` turns it off; no effect in `self-hosted`. Not emitted by the chart |
| `GRAAL_QUOTA_RUNS_CPU_MAX` | `8` | Decision D6 (2026-10-27). DEFAULT cap of a tenant, in vCPUs, for the sum of its runs in progress and its running workspaces (`runs.cpu.max`); replaces the limit of the `default` row of `s_system.quota`. A row with `tenant` scope, set by the platform administrator (`PUT /tenants/{tenantId}/quotas/runs.cpu.max`), takes precedence. Integer > 0, otherwise (empty included) startup stops naming the variable. Chart value (`api.runQuotas.cpu`, otherwise rejected at render time) |
| `GRAAL_QUOTA_RUNS_MEMORY_MAX` | `16` | Decision D6. The same in GiB (`runs.memory.max`). Chart value (`api.runQuotas.memoryGi`) |
| `GRAAL_BILLING_SUBSCRIPTION_VCPU` | *(empty → unknown)* | ADR 0089 (workstream 5). The vCPUs of the annual subscription taken out with the vendor, shown by the "Subscription" page (`GET /subscription-usage`, `self-hosted`, platform administrator) next to the CPU quota of the run namespace and the peak allocated. A strictly positive number, otherwise startup stops naming the variable. Chart value (`billing.subscription.vcpu`, rejected at render time if it is not a number > 0) |
| `GRAAL_PAYMENT_METHOD_GATE` | `false` | Arms the "valid payment method" guard before each run |
| `GRAAL_STRIPE_SECRET_KEY`, `GRAAL_STRIPE_WEBHOOK_SECRET` | *(empty → manual provider)* | L01 (2026-10-10, ADR 0036). Stripe, optional: mapped from the vault's `STRIPE_SECRET_KEY` and `STRIPE_WEBHOOK_SECRET` (§1). Empty: `/stripe/public-key` and `/stripe/create-setup-intent` serve the MANUAL provider, `/stripe/webhook` answers 501 `billing.stripe`. **Secrets** |
| `GRAAL_SIGNUP_INVITATION_SECRET` | *(empty → sign-up closed, 501 on issuance)* | D9 (2026-11-15). Key of the invitations, mapped from the vault's `SIGNUP_INVITATION_SECRET` (§1). < 32 characters: refuses to start. **Secret** |
| `GRAAL_STRIPE_ALLOW_LIVE` | `false` | D9 (2026-11-15). Guardrail: a live Stripe key (`sk_live_…`) is rejected at startup as long as this flag is not `true`. Explicitly set to `false` in dev and prod (Stripe stays in test mode) |
| `GRAAL_STRIPE_PUBLIC_KEY` | *(empty)* | Stripe publishable key (`pk_…`), returned to the console by `GET /stripe/public-key`. Not a secret: chart value (`api.billing.stripePublicKey`) |
| `GRAAL_STRIPE_API_BASE` | `https://api.stripe.com` | Root of the Stripe API; a fake server in tests |
| `GRAAL_BILLING_ISSUER_NAME`, `_ADDRESS`, `_POSTAL_CODE`, `_CITY`, `_COUNTRY`, `_VAT_ID` | *(empty)* | L01 (ADR 0037). The issuer printed on PDF invoices (`graal.billing.us`). Chart values (`api.billing.issuer.*`), not from the vault |
| `GRAAL_BILLING_BANK_NAME`, `GRAAL_BILLING_BANK_IBAN`, `GRAAL_BILLING_BANK_BIC` | *(empty)* | The account to which an invoice is to be paid by transfer (manual provider): printed on the invoice and returned by `GET /stripe/public-key`. Empty: "bank details to be requested from the issuer" |
| `GRAAL_BILLING_SEPA_CREDITOR_IDENTIFIER` | *(empty)* | The issuer's SEPA creditor identifier, printed on mandates and on direct-debited invoices |
| `GRAAL_BILLING_ISSUER_SIREN`, `GRAAL_BILLING_ISSUER_EMAIL` | *(empty)* | L01 wave 2 (ADR 0038). SIREN and electronic address of the issuer, carried by the Factur-X XML (BT-30, BT-34): required by the French e-invoicing rules (BR-FR). Chart values (`api.billing.issuerSiren`, `issuerEmail`) |
| `GRAAL_BILLING_SIGNING_KEYSTORE`, `GRAAL_BILLING_SIGNING_KEYSTORE_PASSWORD` | *(empty → key generated and sealed)* | The PAdES signing key of invoices, mapped from the vault (§1). **Secrets** |
| `GRAAL_CONSOLE_URL` | `http://localhost:5173` | The console's address, used as the link in emails (`public.urls.console`, `console_url` in templates). The chart sets the application host. Before 2026-10-10 it was never set: billing emails failed on this missing link |
| `GRAAL_EDGE_ENABLED` | `false` | ADR 0085: the event-driven edge. False: no AMQP bean, the application starts without a broker, `/api/v1/edge/*` answers 501 and a run targeting an agent device 400 `EDGE_DISABLED` |
| `GRAAL_EDGE_SIGNING_KEY` · `GRAAL_EDGE_PREVIOUS_PUBLIC_KEYS` | *(empty)* | The command signing key (§1, **secret**) and the previous public keys (PEM, comma-separated) |
| `GRAAL_EDGE_ENDORSING_KEY` | *(empty)* | The private key that endorses the key list (§3.1, **secret**, optional): the old key during a rotation; empty, the current key signs the list |
| `GRAAL_EDGE_ENDORSING_KEY_REVOKED` | `false` | True after a LEAK of the old key (edge protocol v1 §3.1, "Leak of A", 2026-11-11): `GRAAL_EDGE_ENDORSING_KEY` signs the `GET /edge/keys` list WITHOUT appearing in it — devices drop it at their next re-read (≤ 1 h). Chart: `edge.endorsingKeyRevoked` |
| `GRAAL_EDGE_BROKER_HOST`, `_PORT`, `_VHOST`, `_USERNAME`, `_PASSWORD`, `_SSL` | `localhost`, `5672`, `/`, `graal-api`, *(empty)*, `false` | The RabbitMQ broker (AMQP 0.9.1 to `amq.topic`, quorum queue `graal.edge.events`). The password is a **secret** (§1) |
| `GRAAL_EDGE_BROKER_AUTO_STARTUP` | `true` | False: neither the event consumer nor the command publisher starts on its own (tests, broker maintenance) |
| `GRAAL_EDGE_MQTT_URL` | *(empty → `wss://<host of GRAAL_DEVICES_API_ENDPOINT>/mqtt`)* | The MQTT URL returned to devices at enrollment |
| `GRAAL_EDGE_RUN_NOT_AFTER` | `PT24H` | Expiry of a run command: past it, the device does not launch and the run goes to `failed` (`RUN_EXPIRED`) |
| `GRAAL_EDGE_LOGS_MAX_LINES_PER_RUN` · `GRAAL_EDGE_ENROLLMENT_CODE_TTL` | `10000` · `PT24H` | Cap on the uploaded log lines kept per run; lifetime of an enrollment code |
| `GRAAL_EDGE_LOGS_MAX_BYTES_PER_RUN` · `GRAAL_EDGE_LOGS_LATE_AFTER_TERMINAL` | `8388608` · `PT10M` | Cap in BYTES on the logs sent per run (in addition to lines); a batch received later than this delay after the run's terminal status is rejected |
| `GRAAL_EDGE_RETENTION` | `P30D` | Retention of uploaded logs (from their time of receipt), of received events (idempotency) and of closed commands |
| `GRAAL_EDGE_EVENTS_DELIVERY_LIMIT` | `10` | `x-delivery-limit` of the quorum queue `graal.edge.events`: beyond it, the message is dead-lettered to `graal.edge.events.dlq` (the consumer returns a transient failure with `basic.reject`, the only one counted) |
| `GRAAL_EDGE_AGENT_IMAGE` | *(empty)* | The edge agent image that `GET /api/v1/edge/install.sh` deploys as a pod on the site's k3s, **pinned by digest** (`^[a-z0-9][A-Za-z0-9.:_/-]*@sha256:[0-9a-f]{64}$`). Empty or of another form (ERROR at startup): the script requires `--image`. Replaces `graal.edge.agent-package` (pip installation, removed) |
| `GRAAL_EDGE_BROKER_AUTH_CACHE_TTL_MS` | `15000` | The broker's authentication cache (`auth_cache.cache_ttl`, emitted by the chart from `edge.authCacheTtlMs`). Revoking a device (debt 61) deletes its MQTT session queues — which cuts its connection — then does so again after this delay + 2 s: otherwise a reconnection within the cache window would find an `allow` decision |
| `GRAAL_EDGE_BROKER_HOOK_PORT` | `0` | DEDICATED port of the broker hook (`/internal/edge/broker/*`). `0`: served on the API port, as before. `> 0`: served ONLY there, and the API port returns 404 on all of `/internal/**` (a NetworkPolicy reserves this port for the broker) |
| `GRAAL_DEVICES_API_ENDPOINT` | *(empty)* | The API URL as devices reach it (ADR 0027); also parameterizes `install.sh` and the edge installation command (empty: no command, `install.sh` returns 400 `EDGE_DISABLED`) |
| `GRAAL_RUN_NAMESPACE` | `graal-run` | Namespace of the workloads. **Received, never created**: `Namespace` is cluster-scoped and the scheduler's permissions are limited to it |
| `GRAAL_INFRASTRUCTURES_KUBECONFIG_ALLOWED_SERVERS` | *(empty)* | Apiservers (exact URLs, comma-separated) that a tenant administrator may target through the kubeconfig of a private infrastructure, in addition to public addresses (2026-10-23, `KubeconfigServerPolicy`). The platform administrator is not subject to it. An infrastructure may name its namespace (`target.namespace`): otherwise `GRAAL_RUN_NAMESPACE` |
| `GRAAL_RUNNER_SERVICE_ACCOUNT` | `graal-runner` | ServiceAccount of job pods, provided by the platform. The scheduler no longer creates a SA, RoleBinding or pull secret per job |
| `GRAAL_RUN_NETWORK_POLICY_ENABLED` | `true` | ADR 0019: one NetworkPolicy per run, created before its pods and owned by its Job. Requires `networkpolicies` create/delete in the Role (infra PR #756); without this permission, the run fails before its Job. `false`: no isolation, stated at startup |
| `GRAAL_RUN_NETWORK_POLICY_DNS_NAMESPACE` | `kube-system` | Namespace of CoreDNS (`k8s-app=kube-dns`), the run's only DNS egress |
| `GRAAL_RUN_NETWORK_POLICY_PLATFORM_NAMESPACE`, `GRAAL_RUN_NETWORK_POLICY_PLATFORM_PORTS` | `graal`, `8080` | graal-api and Keycloak, reached by the run (ports separated by `+`) |
| `GRAAL_RUN_NETWORK_POLICY_EGRESS_CIDRS` | *(empty)* | Egress by address (S3 / RGW): `<cidr>:<port>[+<port>]`, comma-separated. Dev: `10.0.40.1/32:80+443,10.0.40.10/32:7480`. An entry without a port is rejected at startup |
| `GRAAL_OTEL_EXPORTER_OTLP_ENDPOINT` | *(empty)* | ADR 0053: OTLP/HTTP root of graal-api's trace collector (`/v1/traces` appended). Empty: traces are produced (identifiers, W3C propagation), **never exported** |
| `GRAAL_OTEL_TRACES_SAMPLER_RATIO` | `0.1` | Share of ROOT traces sampled (`management.tracing.sampling.probability`), the parent deciding for its children (parent-based). `1.0` for a demonstration or a diagnosis. Default `1.0` until 2026-10-19 |
| `GRAAL_OTEL_RUNS_EXPORTER_OTLP_ENDPOINT` | *(empty)* | The collector as a `graal-run` pod reaches it (`graal.otel.runs.endpoint`): `OTEL_EXPORTER_OTLP_ENDPOINT` of run pods. Empty: `OTEL_*_EXPORTER=none`. **Requires an entry in `GRAAL_RUN_NETWORK_POLICY_EGRESS_CIDRS`** covering its address and port — otherwise the run's NetworkPolicy blocks the export, and graal-api says so at startup (WARN) |

### 2.5 Mail

| Variable | Default | Meaning |
|---|---|---|
| `GRAAL_SMTP_HOST` | `localhost` | SMTP host |
| `GRAAL_SMTP_PORT` | `587` | Port |
| `GRAAL_SMTP_USERNAME` | *(empty)* | Account. **A single name** since S3: `smtp.user` read `GRAAL_SMTP_USER` while `spring.mail` read `GRAAL_SMTP_USERNAME` — two names for the same value, hence a half-configured SMTP depending on which one you set. `GRAAL_SMTP_USER` is still accepted as a fallback |
| `GRAAL_SMTP_PASSWORD` | *(empty)* | Password. **Secret** |
| `GRAAL_SMTP_AUTH` | `false` | `mail.smtp.auth`. Was **hardcoded to `true`**: Jakarta Mail then refused to connect without a password, and `/actuator/health` went DOWN whenever SMTP was not configured |
| `GRAAL_SMTP_STARTTLS` | `false` | `mail.smtp.starttls.enable` — "use STARTTLS **if** the server advertises it". So it guarantees **nothing** on its own |
| `GRAAL_SMTP_STARTTLS_REQUIRED` | `false` | `mail.smtp.starttls.required` — **refuses** the connection if the server does not advertise STARTTLS. Without it, Jakarta Mail falls back to cleartext and still sends `AUTH LOGIN`: the relay password goes out in the clear. Measured on 2026-09-26 against Mailpit (which does not advertise STARTTLS): the `mail` indicator stayed **UP** with `enable: true` alone. `true` on dev and prod |
| `GRAAL_SMTP_HEALTH_ENABLED` | `false` | Mail health check. It **opens an SMTP connection**: an unconfigured feature must not make the platform unhealthy |
| `GRAAL_SMTP_HELO` | `graal.systems` | HELO |
| `GRAAL_SMTP_CONNECT_TIMEOUT_MS` / `GRAAL_SMTP_READ_TIMEOUT_MS` / `GRAAL_SMTP_WRITE_TIMEOUT_MS` | `10000` | `mail.smtp.connectiontimeout` / `timeout` / `writetimeout`. Jakarta Mail has **no timeout** by default: a silent relay blocked sending forever, and `POST /invoices` with it (2026-10-26) |
| `GRAAL_DNS_RESOLVERS` | `1.1.1.1,9.9.9.9` | DNS resolvers of `MailUtils` (MX checks). **`GRAAL_SMTP_NAMESERVERS` is no longer read at all**: it lived in `graal-defaults.yml`, with an empty default, and — precedence being what it is — it overwrote this default with nothing. The key was removed, not moved |

### 2.6 What S3 changes for `deploy/check-env-contract.py`

The check fails when an **exemption becomes obsolete**. Three of its entries are obsolete
now:

| Entry | Why it no longer holds |
|---|---|
| `EMITTED_WITHOUT_READER["GRAAL_RUN_NAMESPACE"]` | **The backend reads it** (`graal.run.namespace`, `NamespaceUtils`). The exemption is to be **removed** |
| `EMITTED_WITHOUT_READER["GRAAL_RUNNER_SERVICE_ACCOUNT"]` | **The backend reads it** (`graal.run.service-account`, `KubernetesJobSchedulerAdapter#prepareServiceAccount`). To be **removed** |
| `READ_WITHOUT_EMISSION_EXPECTED["GRAAL_SEED_USER_PASSWORD"]` | The justification ("the Liquibase seeds do not run, `spring.liquibase.enabled: false`") is **void**: migrations do run. The conclusion holds — the `graal` seed context creates **no** user — but the reason needs rewriting |

Two other entries remain valid with a **rationale to correct**:

| Entry | Correction |
|---|---|
| `READ_WITHOUT_EMISSION_EXPECTED["GRAAL_PLATFORM_DOCKER_CONFIG_JSON"]` | It says "the backend uses it to set a pull secret in the run namespace". **That is no longer true for jobs**: `KubernetesJobSchedulerAdapter` no longer creates that Secret. The *workspace*, *stream*, *datawarehouse* and *endpoint* adapters still do — S6/S7 |
| `NAMES_OUTSIDE_PLACEHOLDER` / relaxed binding | Unchanged |

And **one key removed**: `GRAAL_SMTP_NAMESERVERS` is no longer read. If the chart emits it, it moves
to "emitted without a reader".

**S5 (workstream 11)**: seven more variables are read, all with a default except one —
`GRAAL_SECRETS_SALT_KEY` (mandatory, explicit guard at startup); `GRAAL_S3_ENDPOINT_INTERNAL`,
`GRAAL_S3_ENDPOINT`, `GRAAL_S3_TYPE`, `GRAAL_S3_REGION`, `GRAAL_S3_PATH_STYLE_ACCESS`, `GRAAL_S3_SSL`
(S3 platform defaults); `GRAAL_KEYCLOAK_LOGIN_THEME`, `GRAAL_KEYCLOAK_EMAIL_THEME`. The chart must
emit at least the first two; `GRAAL_SMTP_NAMESERVERS` stays removed.

The variables newly read by the application in S3, **all with a default** (so with no risk of
"Could not resolve placeholder"): `GRAAL_DB_HOST`, `GRAAL_DB_PORT`, `GRAAL_DB_NAME`,
`GRAAL_DB_SSL_MODE`, `GRAAL_JDBC_URL`, `GRAAL_LIQUIBASE_ENABLED`, `GRAAL_LIQUIBASE_CONTEXTS`,
`GRAAL_RUN_NAMESPACE`, `GRAAL_RUNNER_SERVICE_ACCOUNT`, `GRAAL_RBAC_ADMIN_REALM_ROLE`,
`GRAAL_PAYMENT_METHOD_GATE`, `GRAAL_SMTP_AUTH`, `GRAAL_SMTP_STARTTLS`, `GRAAL_SMTP_HEALTH_ENABLED`,
`GRAAL_KEYCLOAK_AGENT_CLIENT_ID`, `GRAAL_KEYCLOAK_UI_REDIRECT_URIS`,
`GRAAL_KEYCLOAK_UI_DIRECT_ACCESS_GRANTS`, `GRAAL_KEYCLOAK_JWKS_ENDPOINT`, `GRAAL_CONSOLE_URL`,
`S3_ACCESS_KEY_ID`, `S3_SECRET_ACCESS_KEY`, `LOKI_PASSWORD`.

### 2.7 Should anything be renamed on the application side?

**No, except the two duplicates above, already fixed.** The `GRAAL_` prefix is the application's only
namespace (58 variables out of 61 carry it); renaming it would cost 61 chart lines
to gain nothing. The three exceptions — `S3_ACCESS_KEY_ID`, `S3_SECRET_ACCESS_KEY`,
`LOKI_PASSWORD` — are not application variables but **changelog parameters**:
their name has to be the one written in the changelog, and prefixing them would break them.

**One point to handle on the `deploy/` side, not here**: Kubernetes injects service links into all
the pods of the namespace, and the `graal-keycloak-http` Service produces `GRAAL_KEYCLOAK_HTTP_PORT`,
`GRAAL_KEYCLOAK_HTTP_SERVICE_HOST`… — **the same namespace**. No collision today,
but a Service named `graal-keycloak` would produce `GRAAL_KEYCLOAK_PORT`, and a variable injected
by the kubelet would overwrite the ConfigMap's without a word. The fix is `enableServiceLinks:
false` on the pod, not renaming 61 variables.

### 2.8 The two legacy leftovers

| Variable | Where | Meaning |
|---|---|---|
| `SPRING_PROFILES_ACTIVE` | everywhere | The default active profiles were removed in S0 |
| `POSTGRES_PASSWORD` | `*/server/…/platform-*.yml` | **The monolith no longer loads these files.** See the dedicated section: the password comes from the Zalando operator, through `secretKeyRef` in `env:` |

## 3. Variables present but inert — S0 state

| Variable | Where | Why it is inert |
|---|---|---|
| `GRAAL_PROXY_TCP_PORT`, `GRAAL_PROXY_HTTP_PORT`, `GRAAL_CATALOG_ID` | `system/extensions/kubernetes-scheduler/.../templates/metastore.proxy.config.yaml.ftl`, inside a `<#noparse>` block | Configuration **of the Hive metastore proxy pod**, not of the backend. The `meta/proxy` module was not imported (Thrift); the template stays so as not to break ConfigMap generation. Already like this in the legacy code |
| `PULSAR_AUTH_TOKEN` | `system/extensions/kubernetes-scheduler/.../templates/{job,pod}.yaml.ftl` | Inside **commented-out** FreeMarker blocks (`<#-- -->`). The cleartext JWT token of the legacy code was replaced by the placeholder. To be named `PULSAR_TOKEN` if the Pulsar line is reactivated |

## 4. Open points

1. ~~**Substitution in Liquibase.**~~ **Done in S3.** The four `${…}` cited by the legacy
   changelogs are wired to `graal.liquibase.parameters.*` (`S3_ACCESS_KEY_ID`,
   `S3_SECRET_ACCESS_KEY`, `GRAAL_SEED_USER_PASSWORD`, `LOKI_PASSWORD`): that is how, and the only
   way, Liquibase substitutes — it does **not** read the environment. The `graal` seed
   context needs none of them, its CSVs carry none (`SeedGraalContextTest` verifies
   it); the legacy contexts do.
2. ~~**`VAULT_TOKEN`**~~ **Closed in S5 ([ADR 0015](../docs/adr/0015-tenant-secrets-are-encrypted-in-the-database.md)).**
   A tenant's secrets are encrypted in the database with `GRAAL_SECRETS_SALT_KEY`; Infisical is not
   used (it would give `graal-api` a write permission it does not have). The Vault adapter
   stays behind the `TenantSecretStore` port, with no Vault to serve it; `VAULT_TOKEN`
   is read by nobody and can be removed from the vault.
3. **`insightsDbPassword`** (internal database of the Starburst DWH) is now **drawn at random on each
   rendering** (`RandomStringUtils.randomAlphanumeric(32)`) instead of being fixed: no environment
   variable, but no persistence either — to be revisited when the DWH is reactivated.
