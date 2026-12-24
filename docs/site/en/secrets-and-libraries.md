---
title: Secrets and libraries
description: How code, dependencies and passwords get into a run — and why a secret does not travel through the job's environment.
---

A job that only reads public files is a demonstration job. A real job needs **its code**, **its
dependencies** and **a credential** to reach a database or a storage. Those three things arrive by
three different paths, and confusing them is the most frequent cause of a run failing on a denied
access.

## Libraries: what lands in `/workspace`

A **library** is a file the scheduler drops into the run's container before starting it. It is the
mechanism by which **the code itself** arrives, not only the dependencies.

Libraries are a shelf shared by the whole organization: every member sees and downloads every library, so never put a
secret in a library.

```bash
# 1. upload the file — the API returns a key
curl -s -X POST "$GRAAL_API/libraries" \
  -H "Authorization: Bearer $TOKEN" -H "X-Tenant: $TENANT" \
  -F file=@processing.py
# → [{"key":"…","name":"processing.py",…}]

# 2. reference the key in the job
#    "libraries": [{"type": "file", "key": "<the returned key>"}]
#    "options":   {"type": "python", "file": "processing.py", …}
```

`options.file` names the file **as it will appear in `/workspace`**, that is, its original name —
not the key.

### Python dependencies

The `python` runtime image installs at start-up whatever it finds in `/workspace`: a
`requirements.txt`, or archives (`.whl`, `.tar.gz`). Upload them as libraries, just like the code.

The install runs **as the container's unprivileged user**, not as root: the image is prepared for
it. You have nothing to configure.

:::note[Why not a custom image?]
You can: each runtime type resolves its image through a configuration table, and you can point it
at yours (see [runtime images](/en/docs/data-platform/runtime-images)). Building an image makes sense when the
dependencies are heavy and stable; a library makes sense when they change along with the code.
:::

## Secrets: what must not lie around

A **project secret** is sealed in the database: encrypted with AES-256-GCM, with a key derived per
tenant, and the key name is used as authenticated data — a secret moved from one entry to another
will not decrypt. Detail on the [security](/en/docs/data-platform/security) page.

When a run starts, an **init container** calls the API back **with the job's identity**, fetches
the secrets the job references **and** that identity is entitled to, and drops them into a file in
the container, `/workspace/secrets/unseal.properties`. The launch script then exports them as
**environment variables of the program**, one per secret, named after the secret.

The detour is not ceremony. It buys three things that variables set in the job definition do not:

1. **The secret does not appear in the job definition**, so not in an export, not in a copied
   configuration, not in a screenshot.
2. **It appears neither in the pod specification nor in a ConfigMap**: it only exists in the run's
   container, for the duration of the run.
3. **Rights apply**: it is the job's identity that asks, not the person who created the job. A
   referenced secret the identity is not entitled to is **left out**, without an error.

### A secret, end to end

```bash
# 1. create the secret: its name becomes the name of the variable
curl -s -X POST "$GRAAL_API/secrets" \
  -H "Authorization: Bearer $TOKEN" -H "X-Tenant: $TENANT" \
  -H 'Content-Type: application/vnd.graal.systems.v1.secret+json' \
  -d '{"name":"PG_PASSWORD","data":"<password>"}'
# → {"id":"…","name":"PG_PASSWORD",…}

# 2. give the job's identity the "Secret Reader" role on that secret (POST /assignments)
# 3. reference the secret in the job: "secrets": ["<secret id>"]
```

```python
# 4. in the run
import os
password = os.environ["PG_PASSWORD"]
```

A secret name that is not a shell identifier (`PG-PASSWORD`) is not exported. The guide
[Secure a project](/en/docs/data-platform/guides/secure-project) walks through these steps with
`graalctl`, rotation included.

### As written, or in base64

The `data` of a secret is stored as you write it. Who opens the secret decides what to write:

| The secret is opened by | Recognised by | Write in `data` |
| --- | --- | --- |
| your program: a job lists it in its `secrets` | | the value as it is |
| the platform: the secret of a data connection | label `lowcode-host` (and `lowcode-api-host` for OAuth) | the **base64** of the value |
| the platform: registry credential, key of a bucket, password of an external warehouse or stream, password or keytab of a Kerberos identity | what designates it | the **base64** of the value |

The platform never guesses: a value that is not base64 where base64 is expected is refused (400), and
a password that happens to be valid base64 would be read as another password.

```bash
# the password of a connection to db.example.internal:5432
curl -s -X POST "$GRAAL_API/secrets" \
  -H "Authorization: Bearer $TOKEN" -H "X-Tenant: $TENANT" \
  -H 'Content-Type: application/vnd.graal.systems.v1.secret+json' \
  -d '{"name":"PG_CONNECTION","data":"'"$(printf %s "$PASSWORD" | base64 | tr -d '\n')"'",
       "labels":{"graal.systems/project":"<project id>","lowcode-host":"db.example.internal:5432"}}'
# → {"id":"…"}: the secret_id of the connection
```

In the console you type the value as it is, in the **New connection** form and when you replace the
value of a secret that the platform opens: the console encodes it. A keytab is the exception, you
paste it already in base64.

A private key keeps its lines: paste it, or import its file, where the console asks for the secret of
an SFTP connection, a service account key, the key of a Snowflake warehouse or the new value of a
secret. It stays masked. A value that a job reads holds on one line only (it becomes an environment
variable): encode a longer text in base64 and decode it in the program.

**After an upgrade**: a connection whose password, token, client secret or key was typed in the
**New connection** form of an earlier version holds it unencoded, so it is refused, or read as another
value when it happens to be valid base64 (8 letters and digits are): replace the value of its secret
once, in the console. If you used to type the base64 yourself in that form, now type the value as it is.

## `options.env`: what belongs there, and what does not

| Put there                                | Do not put there                              |
| ---------------------------------------- | --------------------------------------------- |
| A bucket name, a path, a processing date | A password, an API key, a token               |
| A log level, a feature flag              | A full connection string                      |
| The address of an internal service       | Anything whose leak would force you to rotate |

The short rule: **the environment describes, it does not authenticate.**

## The root key and existing vaults

- **The secrets root key is generated at installation**, backed up, and changed without losing the
  secrets, by a rotation (see [installation](/en/docs/data-platform/installation)).
- **No third-party vault is required.** A tenant that already has one may designate it for its
  secrets.

## Go further

- [Secure a project](/en/docs/data-platform/guides/secure-project) — groups, minimal identity, secrets, audit, step by step
- [A dbt project](/en/docs/data-platform/guides/dbt-project) — a dbt profile that reads its credentials through `env_var()`
- [Security and governance](/en/docs/data-platform/security) — the encryption, in detail
- [Roles and permissions](/en/docs/data-platform/roles-and-permissions) — granting an identity the right to read a secret
- [Runtime images](/en/docs/data-platform/runtime-images) — when to build an image rather than upload a library
