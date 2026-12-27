# ADR 0039 — The tenant vault root rotates, through envelope encryption

**Date**: 2026-10-10 · **Status**: proposed (lot L09 of the "graal complete" program, decided without
asking Vincent as instructed by the brief; to be reread at the PR review) · **Scope**:
`backend/app` (`core/secrets`, `vault`, `app/secrets`), contract (`/secrets-rotation`) · **Partly
replaces**: [ADR 0015](0015-tenant-secrets-are-encrypted-in-the-database.md), on a single point —
"the salt cannot be rotated"

## Context

ADR 0015 seals a tenant's secrets in the database (AES-256-GCM, tenant key derived from
`GRAAL_SECRETS_SALT_KEY` by HKDF, format `enc:v1:`) and accepts that the root never changes:
changing it makes everything unreadable. A root that does not rotate is a security flaw (gap
register, `state.md` line 19): a leak of the root compromises all secrets of all
tenants forever, and no periodic rotation policy is tenable.

Six locations hold sealed values: `s_tenant.tenant.metadata` (S3 credentials, secrets
of the `proxy` and agent clients…), `s_iam.identity_provider.client_secret`, `s_iam.identity.secret`,
`s_system.secret.data`, and the `kubeconfig` field of `s_system.infrastructure.target` and of
`s_system.device.target`.

## Decision

1. **Format `enc:v2:<kid>:<envelope>:<ciphertext>`** (`EncryptedMetadataTenantSecretStore`):
   - a **data key per value** (DEK, random AES-256) encrypts the plaintext (AES-GCM, the
     metadata key as associated data, as in v1);
   - the DEK is **wrapped** by the tenant key (KEK = HKDF-SHA256(root, salt
     `graal/tenant-secrets/v2`, info `tenant:<id>`), the tenant as associated data);
   - `kid` = 8 hexadecimal digits of HMAC-SHA256(root, `graal/tenant-secrets/kid`) — identifies the
     root without revealing it.
2. **Several known roots**: the current one (`GRAAL_SECRETS_SALT_KEY`) seals everything written;
   the previous ones (`GRAAL_SECRETS_PREVIOUS_SALT_KEYS`, commas) open what they sealed.
   An `enc:v1:` value remains readable (current root then previous ones).
3. **Rotation = re-wrapping** (`TenantSecretsRotation`): each `v2` value of a previous
   root gets a new envelope under the current one, **without touching the data
   ciphertext**; each `v1` value is opened then resealed as `v2`. Conditional writes
   (`where <column> = :old`), replayable. Run once per process, by the replica that takes the
   lead (`graal.secrets.rotation.on-startup`, true by default — this is also what moves an existing
   database from `v1` to `v2`), and on demand: `POST /secrets-rotation`; `GET /secrets-rotation`
   returns the number of values per `kid` and `complete`. Platform administrator only. `failed` counts the values the
   pass could not carry over (unreadable, or a conditional write that touched no row); while it is above 0, `complete`
   is false and the pass is to be run again.
   One pass at a time on a replica: `POST` answers 409 `SECRETS_ROTATION_RUNNING` while another one runs.

## Procedure (operator)

1. Generate a root: `openssl rand -hex 16`. In Infisical (graal project, folder `/app`):
   the new one in `GRAAL_SECRETS_SALT_KEY`, the old one in `GRAAL_SECRETS_PREVIOUS_SALT_KEYS`.
2. Restart graal-api (rollout). The first restarted replica that leads takes over the values: with one or two
   replicas, a few seconds after the last old one stops. With three or more it may happen while an old one still
   answers, which cannot open what was taken over: restart once beforehand with the root unchanged and the new
   one listed in `GRAAL_SECRETS_PREVIOUS_SALT_KEYS`, then exchange the two.
3. `GET /api/v1/secrets-rotation` (platform administrator token) until
   `"complete": true` (`values_by_key_id` only holds the current `kid`; `failed` at 0).
4. Remove the old root from `GRAAL_SECRETS_PREVIOUS_SALT_KEYS`, restart.

## Consequences

- A root is retired without loss; its leak now only exposes what has not yet been taken over.
- The data ciphertext does not change at rotation: a rotation costs one envelope per value.
- A new sealed column must go into `TenantSecretsRotation.LOCATIONS` (the context
  test goes through the six locations).
- The chart must be able to pass `GRAAL_SECRETS_PREVIOUS_SALT_KEYS` (optional key of the application
  Secret, `backend/ENV.md`).
- Not done: a per-tenant KEK stored and revocable separately (the KEK stays derived); an
  external key provider (KMS/HSM). Root rotation covers the need of line 19.

## What would change our mind

- A customer who requires their keys in their own KMS/HSM: the KEK would become a KMS key (same format,
  `kid` = the KMS key identifier), the DEK would be wrapped there per call.
- A volume of secrets such that a startup pass would disturb the service: rotation would become a
  bounded batched task, still conditional.

Proof: `EncryptedMetadataTenantSecretStoreTest` (format, re-wrapping with identical ciphertext,
v1 → v2, missing `kid` named), `TenantSecretsRotationContextTest` (real database: six locations
taken over, opened by the new root alone, replayable, unreadable value counted, routes reserved),
`TenantSecretsRotationStartupTest` (which replica runs the pass, and when).

## Correction of 2026-12-25: the pass waits for the lead

The pass asked once, when its replica was ready, whether that replica led. In a rolling update the
outgoing replica still leads at that moment, and a replica alone is elected a few seconds later: nothing
was taken over, and step 3 waited for a `"complete": true` that never came. The pass now waits until its
replica takes the lead, and runs once per process. With an earlier version, `POST /secrets-rotation`
does it; retire the old root only when `complete` is true.

## Clarification of 2026-12-26: several kinds of sealed values were not walked

Since the first version, and up to 0.2.2, the pass did not read these values, and `complete` could be
`true` while they were still under the previous root: IBANs of SEPA mandates, the invoice signing key,
API keys of LLM providers, bodies of actions waiting for an agent approval, webhook trigger secrets,
notification secrets, git passwords of jobs, and the password and IBAN of subscription tickets. They
are walked now. In a JSON column only the sealed text is replaced.

A root retired after such a rotation is still needed by those values: put it back in
`GRAAL_SECRETS_PREVIOUS_SALT_KEYS`, restart, wait for `"complete": true`, remove it again. If it is
lost, these values cannot be opened and have to be entered again; the log names the table and the row.

A sealed value copied out of the database (an exported manifest) is not rewritten: it stops being
accepted once its root is retired.

`SealedValuesAreRotatedTest` now fails when a class starts sealing without saying which column the
pass reads.
