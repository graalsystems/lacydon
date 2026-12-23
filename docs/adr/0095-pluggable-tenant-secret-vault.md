# ADR 0095 — A tenant's secrets vault is pluggable: the database by default, the customer's vault by choice

**Date**: 2026-10-27 · **Status**: **accepted** (Vincent's decision, 2026-10-27: "we keep a vault in the
database. In a company one can always use an external vault the customer chooses: Azure Key Vault or another") ·
**Refines**: [ADR 0015](0015-tenant-secrets-are-encrypted-in-the-database.md) (the port and its stores),
[ADR 0039](0039-the-tenant-vault-root-rotates-by-envelope.md) (root rotation) · **Replaces**: the
`VaultTenantSecretStore` of ADR 0015 (Vault designated by the `vault-endpoint` / `vault-token` metadata)

## Context

ADR 0015 put a tenant's secrets in the database, sealed (AES-256-GCM, per-tenant key derived from
`GRAAL_SECRETS_SALT_KEY`). It kept behind the port a `VaultTenantSecretStore` inherited from the legacy: a tenant
whose metadata carried `vault-endpoint` and `vault-token` wrote into HashiCorp Vault, through an abandoned
library (`com.bettercloud:vault-java-driver`) that **did not verify the certificate** (`SslConfig.verify(false)`),
with no API to configure it, and the factory answered **501 `feature_disabled / tenant-secret-store`** as soon as a
`secret:tenant` sentinel was read without this metadata. It is this "per-tenant Vault" that the decision closes.

A mid-sized company or a public administration often already has a vault (Azure Key Vault, HashiCorp Vault, AWS
Secrets Manager) and a policy that requires credentials to its own systems to live there. The website already says so
(`/docs/secrets-and-libraries`: "A tenant that already has one may designate it for its secrets").

## Decision

### 1. The default does not change; the external vault is the tenant's choice

Without configuration, nothing changes: the encrypted vault in the database (`EncryptedMetadataTenantSecretStore`)
seals everything. A tenant administrator can designate **one** external vault, among three providers:

| Provider | Connection | Authentication | Where a value goes |
|---|---|---|---|
| `azure-key-vault` | `vault_url` (`https://<name>.vault.azure.net`, or Azure's sovereign domains; nothing else) | service principal (`tenant_id`, `client_id`, `client_secret`) or managed identity | secret `<name_prefix>-<secret id>` |
| `hashicorp-vault` | `address` (HTTPS, graal-api's destination guard), `mount` (KV **v2**, `secret`), optional `namespace` | token, or AppRole (`role_id`, `secret_id`) | `<mount>/data/<path_prefix>/<tenant>/<secret id>`, field `value` |
| `aws-secrets-manager` | `region` | access key (`access_key_id`, `secret_access_key`) or default chain | secret `<name_prefix>/<tenant>/<secret id>` |

The **ambient identity** (Azure managed identity, AWS default chain) is that of the graal-api pod, common to all
tenants: allowing it to a tenant is lending them the platform's rights on all the vaults it can
see. It is therefore **closed by default** (`graal.secrets.external.ambient-identity`, false): 501
`feature_disabled / secret-store/ambient-identity`. An operator of an installation at the customer's, sole tenant, opens it.
`graal.secrets.external.providers` (all three by default) lists the admitted providers; another answers 501
`secret-store/<provider>`.

### 2. Where it is configured: the tenant administration API (additive contract)

| Operation | Role |
|---|---|
| `GET /secret-store` (`getSecretStore`) | the provider, the **non-secret** parameters, the **names** of the credentials set, where writes go, the number of values in the database and in the external vault |
| `PUT /secret-store` (`updateSecretStore`) | designates or modifies the vault; **verified before being saved** (write then read back of a probe value; Vault deletes it, Azure and AWS keep a secret `<name_prefix>-check`, their deletion being only soft) |
| `DELETE /secret-store` (`deleteSecretStore`) | removes the external vault; refused as long as a value lives there |
| `POST /secret-store/check` (`checkSecretStore`) | replays the verification, returns `ok` and the named code of the failure |
| `POST /secret-store/migrate` (`migrateSecretStore`) | moves existing values to the external vault (`to: external`) or brings them back to the database (`to: database`) |

All require `/tenant/admin` on the tenant, **before** reading the body (`RightBeforeValidationTest`). Changing
provider or vault (`vault_url`, `address`, `mount`, `namespace`, `region`) while values live in
the old one: **409 `SECRET_STORE_IN_USE`** — they must be brought back first, otherwise they would become unreadable.

### 3. The credentials for connecting to the external vault

- They live in `s_system.secret_store.credentials`, **sealed by the database vault** (a single `enc:v2:` value,
  associated data `secret-store:<tenant>:credentials`), and are therefore covered by the root rotation (ADR 0039,
  `TenantSecretsRotation.LOCATIONS`).
- They are **never returned**: `GET` only gives their names (`credentials_set`). A `PUT` that cites none keeps
  the previous ones (rotation of a single credential), except on a provider change.
- They never go through the MCP server: an agent reads the state and runs the verification, it does not configure.

### 4. What goes into the external vault, what always stays in the database

**Goes into the external vault**: the **tenant's secrets** (`/secrets`, table `s_system.secret`) — its credentials
to its own systems, bucket keys, warehouse passwords, Teams URLs. The `data` column only keeps
a **reference** `ext:v1:<provider>:<name>`. A value is read **by its shape**: `enc:` is opened in the database,
`ext:` in the external vault, whatever the write setting — a database where both coexist is read without
migration.

**Always stays in the database**, sealed: everything the platform generates or needs to **serve** the
tenant, including when its vault is unreachable — the tenant's metadata (platform S3 keys, secrets
of the Keycloak clients), the secret of identities, of identity providers, kubeconfigs, LLM provider keys,
webhook HMAC secrets, git SAS passwords, **and the credentials of the external vault itself**. The
root `GRAAL_SECRETS_SALT_KEY` stays in the platform vault (Infisical), never in the database.

### 5. Unreachable external vault: a named error, never a 500

| Case | Code | Status |
|---|---|---|
| network, timeout (20 s), 5xx, rate limiting | `SECRET_STORE_UNAVAILABLE` | **502** |
| 401/403: credentials refused, missing rights | `SECRET_STORE_DENIED` | **502** |
| the referenced value no longer exists in the vault | `SECRET_STORE_VALUE_MISSING` | **502** |
| an `ext:` reference without a configured vault, or from another provider | `SECRET_STORE_NOT_CONFIGURED` | **409** |
| invalid parameters | `SECRET_STORE_INVALID` | **400** |

A run that reads a secret of an unreachable vault fails at launch with this code. Reading a secret through the API
(`GET /secrets/{id}`) no longer opens the value (it is never returned): listing and reading its metadata does not depend
on the external vault. No cache of clear values: a rotation in the customer's vault is seen at the next run.

### 6. Migration there and back

1. `PUT /secret-store` (verified) — **new** values go into the external vault (`writes: external`).
2. `POST /secret-store/migrate {"to":"external"}` — each `enc:` value is opened, written to the external vault,
   then the row is switched to the reference by a **conditional** write (`where data = :old`): a concurrent
   write wins, the value is counted `skipped` and taken up on the next pass. Sequential, replayable.
3. Back: `PUT … {"writes":"database"}`, then `POST /secret-store/migrate {"to":"database"}` (the value is read back,
   resealed in the database, the row updated, then deleted from the external vault), then `DELETE /secret-store`.

### 7. The inherited Vault is removed

`VaultTenantSecretStore`, `VaultRepositoryAdapterFactory(Impl)`, `HashiCorpVaultRepositoryAdapter` and the
`vault-java-driver` dependency are deleted; the `vault-endpoint` / `vault-token` metadata no longer designate anything. A
`secret:tenant` / `secret:platform` sentinel (none on the target platform: Vault never ran there) remains
recognized so as not to be taken for a clear value, and answers `501 feature_disabled / legacy-vault-sentinel`:
the value has to be entered again.

## Consequences

- **Network**: graal-api must be able to reach the customer's vault. At the operator's, graal-api's egress
  is closed by default: one opening per vault (`*.vault.azure.net:443`, `login.microsoftonline.com:443` for a service
  principal), set on the operator's infrastructure side, in dev then in prod. At the customer's, it is their network.
- **Real Azure proof** (2026-10-27): `AzureKeyVaultSecretStoreLiveTest` green against the proof vault
  `graal-proof-kv-a27e` (francecentral, RBAC, purge protection disabled), service principal limited to the role "Key
  Vault Secrets Officer" on this vault only. It found a defect, fixed: the directory's refusal (wrong secret)
  arrives raw (`MsalServiceException`) and came out as `SECRET_STORE_UNAVAILABLE` instead of `SECRET_STORE_DENIED`.
- **Private address** (on-premises Vault): refused by the destination guard like a data connection; opened
  by the operator with `graal.connections.allowed-cidrs`, never loopback.
- **Deletion**: Azure keeps a deleted secret for its retention period (soft delete), AWS at least seven days
  (recovery window), Vault KV v2 erases all its versions (`DELETE …/metadata/…`).
- **Console**: "Secrets vault" screen in tenant administration. **MCP**: `get_secret_store` and
  `check_secret_store` (read and verification, no credential).
- **Gap register**: line F8.11b.

## What would change our mind

- A customer who requires **all** their secrets, including those the platform generates for them (S3 keys, Keycloak
  secrets), to live in their vault: that would need a local cache and accepting that an unreachable vault prevents the
  tenant from logging in — an availability decision, not just a storage one.
- A fourth provider requested (GCP Secret Manager, CyberArk, Thales CipherTrust): the
  `ExternalSecretStoreAdapter` port receives it without touching the rest.
- A latency measured too high at run launch (one read per secret and per run): a bounded cache, invalidated on
  write, with its own decision on the lifetime of a clear value in memory.
