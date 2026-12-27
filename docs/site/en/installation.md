---
title: Installation
description: Prerequisites, the two namespaces, what your platform team provides, and the environment variables that decide whether the installation works.
---

**graal Data Platform** installs **on your side**, through a Helm chart, into two namespaces of a
Kubernetes cluster you administer. This page states what you need before you start, what the
platform expects from your platform team, and which objects the installation creates — or does not
create — in your cluster.

## What you need

| Item                                        | Details                                                                                                                                                                                                                              |
| ------------------------------------------- | ------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------ |
| **Kubernetes**                              | A distribution that provides an ingress controller, certificate management, secret synchronisation and a PostgreSQL operator (see below). Two namespaces, provided by your platform team. Pods follow the **PSA restricted** profile |
| **PostgreSQL**                              | A dedicated application database. The reference deployment uses an operator that generates the role passwords itself                                                                                                                 |
| **Keycloak 26**                             | One realm per tenant, plus an administration realm. Federating your own directory is possible                                                                                                                                        |
| **S3 object storage**                       | MinIO, Ceph RGW or equivalent: data buckets and Apache Iceberg tables                                                                                                                                                                |
| **An SMTP relay**                           | Invitations, notifications, password resets. Without it those features stay silent — the platform still starts                                                                                                                       |
| **An ingress controller and a certificate** | A single hostname is enough: the console and the API share it                                                                                                                                                                        |
| **An image registry**                       | One you control: platform images and runtime images (Python, Spark, Jupyter, VS Code)                                                                                                                                                |

The SQL engine (Trino) and the experiment-tracking facade (compatible with the MLflow client, of which
it implements a subset) are deployed by the platform; you do not need to provide them.

One constraint worth knowing about the registry: the public **runtime images** repository must be
pullable **anonymously**: the execution namespace holds no standing pull secret. A private runtime
image (the GPU variants, under NVIDIA licenses) is pulled with a read-only credential that the platform
hands **to the run**, in a secret created at its launch and deleted with it
(`GRAAL_RUNTIME_PRIVATE_PULL_USERNAME`). The platform images themselves may come from a private
repository. Each runtime image is a chart value:
changing registry means changing those values, without touching any code.

## The two namespaces

The installation occupies **two** namespaces, and the split is structural:

| Namespace             | What lives there                                 | Why                                                                                                                                    |
| --------------------- | ------------------------------------------------ | -------------------------------------------------------------------------------------------------------------------------------------- |
| application namespace | console, API, low-code engine, platform services | this is the platform's trust zone                                                                                                      |
| execution namespace   | **users'** jobs and workspaces                   | a workspace runs user code: **no platform secret** is mounted there; only a run's ephemeral secrets live there, for the run's duration |

In the reference deployment they are called `graal` and `graal-run`. This separation is what lets us
say that a user running arbitrary code cannot read the platform's credentials: they are not in their
namespace.

Public runtime images are pulled **anonymously** from a public repository of your registry, with no
pull secret, for the same reason. Corollary: **nothing confidential, and never a customer's image, in that
repository.**

## What the installation does not create

This is deliberate, and it is checked when the chart is rendered: the installation **neither creates
nor requests the right to create**:

- **no namespace** — a namespace is a network boundary and a resource ceiling: it does not declare
  itself;
- **no `Secret`**;
- **no cluster-scoped object**: no `ClusterRole`, no `ClusterRoleBinding`, no `StorageClass`, no
  `ClusterIssuer`;
- **no CRD installed by the Data Platform** — the reference deployment does, however, **consume** the custom
  resources of four families provided by your platform: ingress, certificates, secrets and
  database;
- **no `Role`, `RoleBinding`, `NetworkPolicy`, `ResourceQuota` or `LimitRange`**: your guard rails
  stay yours, and a tenant that writes its own RBAC has no visible ceiling.

So what your platform team provides **once**, before the installation: the two namespaces with their
quota and network policy, an execution `ServiceAccount` in the execution namespace, and a
**namespaced** `Role` (the generic `graal-runtime` chart describes it) that lets the API create there,
for each run, its jobs and pods, services, configmaps, ephemeral secrets and `NetworkPolicy`, then
delete them with it. The API creates no `ServiceAccount` and no `RoleBinding`.

### A namespace for databases and dedicated SQL engines

A managed database, or the SQL engine dedicated to an organization, runs for months next to its data. It
never runs in the execution namespace, where users run their code: the API refuses it there. Give each
organization that needs one its own namespace, prepared with the same chart and two more options (and
`platformNamespace` when the API does not live in `graal`):

```bash
helm upgrade --install graal-runtime-acme deploy/graal-runtime --namespace acme \
  --set runNamespace=acme \
  --set managedDatabases=true \
  --set managedSqlEngines=true
```

- `managedDatabases` adds the StatefulSets and their volumes;
- `managedSqlEngines` adds `patch` on Secrets: a dedicated engine that was stopped **cannot start again**
  without it, because its credentials are renewed at each start.

These workloads pass the `restricted` Pod Security level: you can enforce it on the namespace. The images of the
databases come from your registry (`api.managedDatabaseImages.postgresql`, `.mysql`, `.mariadb` in the values of the
platform); there is no default, and an engine without an image answers 501.

Then, as the platform administrator, declare an infrastructure that targets the namespace and is **private** to the
organization (`POST /infrastructures?private_tenant_id=<organization>`). Without that parameter it is shared by every
organization, and the API refuses to put a database or a dedicated engine on it.

Finish with `POST /infrastructures/{id}/check`. It asks the cluster, one right at a time, what the API may do in that
namespace. The rights marked `required: false` are the ones a namespace for runs does without: here, `patch secrets` and
the `statefulsets` must be allowed too.

A dedicated engine connected to the lake reads the files of its tables at the address of the object storage
(`polaris.storage.endpoint` in the values of the platform, by default `api.s3.endpointInternal`), and its network rules open
that address only. The API resolves the name again every minute: a storage that moves is followed without a restart. Two cases
need a hand:

- **a storage inside the cluster**: a network rule by address matches the pods with some network plugins, the address of the
  Service with others. If the queries of the engine end in `DATAWAREHOUSE_QUERY_TIMEOUT`, put the storage behind a headless
  Service (`clusterIP: None`), whose name gives the addresses of the pods, or add a NetworkPolicy of yours that lets the
  namespace of the engine reach them: policies add up;
- **a storage whose name gives other addresses at every answer**, like the public endpoint of a large cloud: open its ranges
  with a NetworkPolicy of yours.

An engine takes its access rules and its addresses (the API, the storage) from the platform **when it starts**. After an
update of the platform, or when one of these names changes, restart each dedicated engine: from the page of the warehouse
in the console, or with `POST /datawarehouses/{id}/rotate`. An engine created before the platform served the lake has to be
created again to read it.

Practical consequence: **the Data Platform cannot be installed with a cluster-admin account by accident**, and an
audit of your permissions does not have to trust our documentation — the rendered chart can be read.

## The variables that matter

The chart exposes many; six families decide whether the installation works.

### `GRAAL_SECRETS_SALT_KEY` — mandatory, backed up, rotatable

This is the root key of the tenant vault: a project's secrets (your credentials to your own systems)
are **encrypted at rest** in the database, with **AES-256-GCM**, using a key derived from this salt
through **HKDF-SHA256** — a distinct key per tenant, so that a value copied from one tenant to another
does not open.

- **Mandatory**: missing, too short or empty, the API **refuses to start**, naming the variable. It
  is the only setting whose absence stops start-up, and that is deliberate — silently falling back to
  a default key would be worse than refusing.
- **Rotatable**: each secret is encrypted with a data key, itself sealed by the root (envelope
  encryption, `enc:v2` format). To change the root, put the new one in `GRAAL_SECRETS_SALT_KEY`, the
  old one in `GRAAL_SECRETS_PREVIOUS_SALT_KEYS`, and remove the old one when `GET /secrets-rotation`
  returns `complete: true`. If you removed an old root after a rotation made with version 0.2.2 or
  earlier, which left several kinds of secrets under it, put it back in
  `GRAAL_SECRETS_PREVIOUS_SALT_KEYS`, restart, wait for `complete: true`, then remove it again. `failed` counts the
  values a pass could not carry over, named in the API log: those changed by somebody else while the pass wrote them
  are taken over when you send `POST /secrets-rotation` again, unreadable ones need the root that sealed them. If
  `complete` stays `false` while `failed` is 0 and `endpoints_on_previous_key` is empty, a replica that had not restarted
  yet wrote a value under the old root: send a `POST` too. A `POST` sent while a pass is still running answers 409
  `SECRETS_ROTATION_RUNNING`: send it again a moment later.
- **With three replicas or more**, a restarted replica can seal values with the new root while another, not restarted
  yet, still answers requests: that one cannot open them, and those requests fail until it restarts. To avoid it,
  restart once more beforehand: the root unchanged, the new one in `GRAAL_SECRETS_PREVIOUS_SALT_KEYS`. Every replica
  then opens both, and you can make the two roots change places.
- **Model serving endpoints** take two access keys from the root. While the old root is listed, endpoints already
  deployed keep answering and their pods can restart. After the restart of the API, and on
  `POST /secrets-rotation`, the platform writes their Deployments again with the new root: their pods are
  replaced, so the cluster needs room for the new ones. `endpoints_on_previous_key` in
  `GET /secrets-rotation` names the endpoints (organization and endpoint ids) that still need the old root, and
  `complete` stays `false` while the list is not empty, stopped endpoints included. An endpoint that stays there
  has pods not yet replaced, or a cluster the API cannot reach (the API log says which): fix that and send
  `POST /secrets-rotation` again, or delete the endpoint and create it again. Removing the old root while it is
  listed stops it from answering. An endpoint written under a root that is not listed is not reported and does not
  answer: put that root back in `GRAAL_SECRETS_PREVIOUS_SALT_KEYS`, restart, wait for `complete: true`, then remove
  it again.
- Generate it before the first installation, e.g. `openssl rand -hex 16` (at least 32
  characters), then back it up the way you back up a database encryption key. **Losing it is losing
  the projects' secrets.**

#### Giving the root from somewhere else

By default the chart reads the root from the application Secret. `api.saltKeyFrom: external` changes this:

- the chart gives `graal-api` neither `GRAAL_SECRETS_SALT_KEY` nor `GRAAL_SECRETS_PREVIOUS_SALT_KEYS`;
- it no longer requires them in the Secret;
- something else MUST give the property `graal.secrets.salt-key` when `graal-api` starts, for example an add-on module.
  Without it, `graal-api` refuses to start.

`api.extraEnv` passes settings, `api.extraVolumes` and `api.extraVolumeMounts` pass files and directories.

What it does not do:

- It does not provide the root. The chart only stops mounting it.
- It does not move your root. On an existing installation, give the same value: another one opens none of the secrets
  already stored.
- It does not keep the root out of the memory of `graal-api`.

### Object storage

| Variable                                                                         | Role                                                                                                                                                                     |
| -------------------------------------------------------------------------------- | ------------------------------------------------------------------------------------------------------------------------------------------------------------------------ |
| `GRAAL_S3_ENDPOINT_INTERNAL`                                                     | **Required to create a tenant**: the address through which the API and the pods reach the storage. Without it, creating a tenant fails with `TENANT_CONFIGURATION_ERROR` |
| `GRAAL_S3_ENDPOINT`                                                              | The storage's **public** URL, the one handed to users. Falls back to the internal address                                                                                |
| `GRAAL_S3_TYPE`, `GRAAL_S3_REGION`, `GRAAL_S3_PATH_STYLE_ACCESS`, `GRAAL_S3_SSL` | The defaults applied to every tenant                                                                                                                                     |

The two addresses are separate because in practice they almost always differ: a pod reaches the
storage through an internal service name, a user through a public one.

### `GRAAL_API_INTERNAL_URL`

The origin through which a pod in the execution namespace **reaches the API back**. The chart sets it to
the API Service address (`api.internalUrl` to change it). Outside the chart it is empty, and its
absence is invisible: **runs fail with no explicit message in the interface**. Verify it with a first
real run rather than by reading health probes.

### Keycloak

| Variable                                                                                                                         | Role                                                                                     |
| -------------------------------------------------------------------------------------------------------------------------------- | ---------------------------------------------------------------------------------------- |
| `GRAAL_KEYCLOAK_URL`                                                                                                             | Keycloak's **public** origin. The expected token issuer is `<origin>/realms/<realm>`     |
| `GRAAL_KEYCLOAK_AUTH_ENDPOINT_INTERNAL`                                                                                          | The same, as seen from a pod                                                             |
| `GRAAL_KEYCLOAK_JWKS_ENDPOINT`                                                                                                   | Where to **download** the public keys. Does not change which issuer is accepted          |
| `GRAAL_KEYCLOAK_ISSUERS`                                                                                                         | The list of origins accepted as issuer                                                   |
| `GRAAL_KEYCLOAK_ADMIN_REALM`, `GRAAL_KEYCLOAK_ADMIN_CLIENT_ID`, `GRAAL_KEYCLOAK_ADMIN_USERNAME`, `GRAAL_KEYCLOAK_ADMIN_PASSWORD` | The account that **provisions** tenant realms                                            |
| `GRAAL_KEYCLOAK_UI_CLIENT_ID`, `GRAAL_KEYCLOAK_UI_REDIRECT_URIS`                                                                 | The console's public client and its allowed redirect URIs                                |
| `GRAAL_KEYCLOAK_AGENT_CLIENT_ID`                                                                                                 | A tenant's "graal Application": the identity of [MCP agents](/en/docs/data-platform/mcp) |

The part that costs the most time: **the public origin freezes the tokens' issuer (`iss`)**. A token
obtained from outside is rejected inside — and the other way round — if the two views do not point at
the same hostname. That is why the public origin and the internal origin are two separate settings,
and why only the first decides what is accepted.

### Database

The host, the port and the database are not three independent settings but **a single URL**. The
password, in the reference deployment, comes from the PostgreSQL operator and never from a vault: two
sources of truth for the same secret, one of them silently ignored, is a rotation that breaks the
application with nothing tying it to its cause.

Mind the TLS mode: some managed PostgreSQL distributions **refuse any cleartext connection**. Where
the database is managed, require TLS explicitly.

### Mail

`GRAAL_SMTP_HOST`, `GRAAL_SMTP_PORT`, `GRAAL_SMTP_USERNAME`, `GRAAL_SMTP_PASSWORD`,
`GRAAL_SMTP_AUTH`, `GRAAL_SMTP_STARTTLS`.

Mail is **optional**: until it is configured the platform works and the mail health indicator stays
off rather than declaring the platform unhealthy. An unconfigured feature must not turn the whole
thing red.

## Verifying the installation holds

In this order, because each step assumes the previous one:

1. **The API starts.** If it refuses, it **names** the missing variable — read the pod log before
   looking anywhere else.
2. **A tenant can be created.** This is what exercises the object storage and Keycloak provisioning.
3. **A user signs in** to the console through Keycloak. This is what exercises the public origin and
   the redirect URIs.
4. **A job really runs**, and its log comes back. This is the only check that exercises the execution
   namespace, the provided `ServiceAccount`, image pulling and `GRAAL_API_INTERNAL_URL`. **A platform
   with green probes may well never execute a single run**: do not stop before this step.

## Further reading

- [Sovereignty and architecture](/en/docs/data-platform/sovereignty) — what stays with you, and why
- [Security and governance](/en/docs/data-platform/security)
- [Architecture](/en/docs/data-platform/architecture) — components and network
- [AI agents (MCP)](/en/docs/data-platform/mcp)
