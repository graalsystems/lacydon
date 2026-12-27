# Installing graal (Lacydon) on a standard Kubernetes cluster

Lacydon is the name of the open-source core of graal Data Platform; the charts, images and commands keep their `graal-*` and `graalctl` names.

This guide installs graal **outside the operator's own platform**, on any conformant Kubernetes
cluster, using the charts in `deploy/` and their **vanilla** profile. It assumes no Zalando
PostgreSQL operator, no NGINX Inc. controller (`VirtualServer` CRD), no Kyverno, no cert-manager, no
Infisical operator and no `local-path` StorageClass.

It was run end to end on **2026-10-02** on a **kind v0.30.0 (Kubernetes 1.34.0)** cluster,
with the `standard` StorageClass, the **ingress-nginx 1.15.1** controller (chart 4.15.1), a bare PostgreSQL 17 and
none of the CRDs listed above: all 4 pods `Ready`, `/actuator/health` returning 200, the console served over HTTPS by
the Ingress (§6). What has **not** been verified is listed in §8.

| File | Purpose |
|---|---|
| `deploy/graal/values-vanilla.example.yaml` | sample values for the application chart (API, low-code engine, console) |
| `deploy/keycloak/values-vanilla.example.yaml` | sample values for the identity chart (dedicated Keycloak, `admin` realm) |
| `deploy/install/graal-run-rbac.yaml` | the permission `graal-api` needs on the execution namespace — **to be applied by the cluster administrator** |
| `deploy/graal/values-openshift.example.yaml`, `deploy/keycloak/values-openshift.example.yaml` | **OpenShift** overlays (`restricted-v2` SCC, arbitrary UID), to stack on top of the vanilla profile (§10) |
| `deploy/airgap/` | **air-gapped** installation: `bundle.sh` (charts + images + digest manifest), `install.sh` (local registry, image overlay) — §11 |
| `docs/guides/sso-windows-single-tenant.md` | Windows SSO through Keycloak's Kerberos (SPNEGO), single-tenant installations only: the chart's `global.graal.kerberos` setting (`deploy/keycloak/values-kerberos.example.yaml`), keytab, `krb5.conf`, browsers, risks (the journey was **proven on the Docker test bench against Samba AD** on 2026-11-26, `dev/smoke/sso-spnego.sh`; Windows AD and real browsers not exercised) |
| `deploy/check-charts.sh` | chart checks; on every run it renders and verifies both the vanilla AND OpenShift profiles |

`deploy/postgres` (the Zalando CR) **is not used** in this profile: you provide the database.

---

## 1. Prerequisites

| Prerequisite | Required | Tested on 2026-10-02 | Reference installation (for comparison) |
|---|---|---|---|
| Kubernetes | ≥ 1.29 (`networking.k8s.io/v1` Ingress, Pod Security Admission) | kind, 1.34.0 | k3s 1.31 |
| Pod Security Admission | both namespaces in `restricted` (§2); every pod in the charts complies | yes | same + Kyverno |
| Ingress controller | a `networking.k8s.io/v1` controller and its `IngressClass` | ingress-nginx 1.15.1 | NGINX Inc. (`VirtualServer`) |
| TLS certificates | a `kubernetes.io/tls` Secret covering `app.<domain>` and `identity.<domain>` — **or** cert-manager (optional) | self-signed Secret provided | cert-manager, namespaced dns01 Issuer |
| PostgreSQL | ≥ 15, two databases (`graal`, `keycloak`) and two owner roles (§4.3) | PostgreSQL 17 (bare StatefulSet) | Zalando operator |
| StorageClass | **none** for the graal charts (they create no PVC); whatever your PostgreSQL uses | `standard` (for PostgreSQL) | `local-path` |
| Application secrets | a Kubernetes Secret that you create (§4.2) — kubectl, sealed-secrets, external-secrets, Vault… | `kubectl create secret` | Infisical operator |
| Image registry | **`global.imageRegistry` is mandatory** (no default): the registry that serves the graal images — the one your vendor gives you, with its credentials, or **your** mirror (§11). Chart references are relative to it, runtimes included; Keycloak: the full `keycloakx.image.repository` | images loaded with `kind load` | Harbor robot account |
| CRDs, cluster permissions | **no CRD** and **no cluster-scoped object** rendered by the vanilla profile; `graal-api` has no cluster permission (§3) — proven on k3d on 2026-10-10 (`dev/k3d/platform/checks/no-crd-no-cluster-admin.sh`) | — | same |
| Helm | ≥ 3.14 | 3.x | ArgoCD |
| Resources (`graal` namespace, excluding PostgreSQL) | limits 3.7 CPU / 4.1 Gi; requests 0.93 CPU / 2.0 Gi (`deploy/check-quota.py` on the vanilla rendering) — plus whatever executions consume in `graal-run` | — | 8 CPU / 16 Gi quota |
| CNI enforcing NetworkPolicy | **recommended**: `graal-api` sets one NetworkPolicy per execution in `graal-run` (isolation between executions) | kindnet (does not enforce them — §8) | Cilium |
| S3 object storage | needed to **create a tenant** (not to start): MinIO, Ceph RGW, SeaweedFS… | no | Ceph RGW |
| SMTP relay | optional | no | SendGrid |

> **ingress-nginx** is the tested controller. The community project has announced its retirement
> (Kubernetes blog, "Ingress NGINX Retirement", 2025-11-11): check its status before you settle on
> it. The `ingress` profile works with any other controller, provided you reproduce through
> `ingress.annotations` the four settings described at the top of `deploy/graal/templates/ingress.yaml`
> (3600 s timeout on `/api`, no body size cap, no buffering of the SSE stream, HTTP → HTTPS
> redirect).
>
> On **Traefik** (the controller of k3s), also set
> `ingress.exactPathAnnotations: { traefik.ingress.kubernetes.io/router.priority: "1000" }`. Without it the
> console answers in place of `/push` and `/mqtt`: live notifications and edge boxes never connect.

## 2. The two namespaces

| Namespace | What lives there | Who writes to it |
|---|---|---|
| `graal` | the API, the low-code engine, the console, Keycloak, the Secrets you provide | `helm` (you) |
| `graal-run` | user executions (Jobs, workspaces) | **`graal-api` alone**, at run time, through the permission in §3. No chart puts anything there, and you put **no** Secret in it: user code runs there |

The names are fixed by the charts (`namespace: graal`, `wiring.runNamespace: graal-run`).

```sh
for ns in graal graal-run; do
  kubectl create namespace "$ns"
  kubectl label namespace "$ns" \
    pod-security.kubernetes.io/enforce=restricted \
    pod-security.kubernetes.io/enforce-version=latest
done
```

Recommended (not provided here, because it is specific to your network): a `ResourceQuota` and a
"default-deny" NetworkPolicy on `graal-run`, allowing egress to `graal-api` (port 8080) and
DNS.

**Open your object storage to the executions.** `graal-api` gives each execution its own NetworkPolicy, which
reaches DNS, the platform and its own pods, nothing else. If your network plugin enforces NetworkPolicies, an
execution cannot read its files until you open the storage, in one of two ways:

- a storage **outside** the cluster: its addresses in the values of `deploy/graal`,
  `api.runEgressCidrs: "10.0.40.0/24:443"` (comma-separated, `+` between two ports);
- a storage **inside** the cluster: a NetworkPolicy of yours on `graal-run` (policies add up). Whether a rule by
  address matches a Service, its pods or neither depends on the plugin.

## 3. The permission `graal-api` needs on `graal-run` (cluster administrator)

`graal-api` creates the Jobs, Deployments, Services, ConfigMaps, Secrets and NetworkPolicies of
executions **in `graal-run`**. This permission is a `Role` in `graal-run` bound to the ServiceAccount
`graal/graal-api`: the binding **crosses** namespaces, so it is for the cluster administrator
to grant it, not the charts (which render neither Role nor RoleBinding).

```sh
kubectl apply -f deploy/install/graal-run-rbac.yaml
```

The file creates three objects: the `graal-runner` ServiceAccount (used by executions, token not
mounted), the `graal-scheduler` Role and its RoleBinding. Every rule is commented there. What it does **not
open**: no wildcard, nothing on `roles`/`rolebindings`, neither `exec` nor `attach`, nothing outside `graal-run`.
What it **does open, and you should know about**: `get secrets` applies to all of `graal-run`.

It is a faithful copy of the chart the reference operator applies;
`deploy/check-charts.sh` verifies that it has not drifted from it.

## 4. The Secrets you provide (`graal` namespace)

No chart creates a Secret. The names below are those used in the sample files; if you change them,
change them in both places (chart values and command).

### 4.1 Registry access

```sh
kubectl -n graal create secret docker-registry graal-registry \
  --docker-server=<the host of global.imageRegistry> \
  --docker-username='<robot account provided by the vendor>' --docker-password='<token>'
```

With a mirror that needs no credentials: `imagePullSecrets: []` (and `keycloakx.imagePullSecrets: []`).

### 4.2 The application Secret (`existingSecret`)

Read by `deploy/graal` **and** by `deploy/keycloak` (it is the same Secret). The key names are those
in `backend/ENV.md`.

| Key | Required | Meaning |
|---|---|---|
| `KEYCLOAK_ADMIN_USERNAME`, `KEYCLOAK_ADMIN_PASSWORD` | yes | bootstrap account of Keycloak's `master` realm, **and** the account `graal-api` uses to create tenant realms |
| `PLATFORM_ADMIN_PASSWORD` | yes | password of `platform-admin`, graal's administration user (`admin` realm) |
| `GRAAL_INTERNAL_CLIENT_SECRET` | yes | secret of the `graal-internal` machine client (internal calls) |
| `GRAAL_SEED_CLIENT_SECRET` | yes | secret of the `graal-seed` client (created only if `realm.seedClients: true`) |
| `KEYCLOAK_FEDERATED_CLIENT_SECRET` | yes | secret of the federation client of the tenant realms |
| `S3_ADMIN_ACCESS_KEY_ID`, `S3_ADMIN_SECRET_ACCESS_KEY` | yes | object storage administration account (creates the tenant buckets) |
| `GRAAL_SECRETS_SALT_KEY` | yes — **change it only by rotation** | root key for the encryption of tenant secrets (≥ 32 characters). REPLACING it without a rotation makes everything sealed with it unreadable: generate it once, back it up outside the cluster, and change it only while keeping the old one in `GRAAL_SECRETS_PREVIOUS_SALT_KEYS` until the rotation is complete (ADR 0039) |
| `GRAAL_SECRETS_PREVIOUS_SALT_KEYS` | no | PREVIOUS roots of `GRAAL_SECRETS_SALT_KEY`, comma-separated, for the duration of a rotation (ADR 0039, `enc:v2` format): removed once `GET /secrets-rotation` returns `complete: true`, which also waits for the serving endpoints: their Deployments are written again with the new root, so their pods are replaced, and `endpoints_on_previous_key` names those still on an old one (ADR 0063). Absent = no rotation in progress |
| `ALTCHA_HMAC_KEY` | yes | key that signs the challenge a browser solves to open a support ticket without an account (≥ 32 characters) |
| `WORKSPACE_SESSION_KEY` | no | session key of the workspaces (≥ 16 bytes, 32 recommended). Absent: opening a workspace answers 501 |
| `KEYCLOAK_FEDERATED_CLIENT_ID` | no | id of the federation client |
| `SMTP_USERNAME`, `SMTP_PASSWORD` | if `api.smtp.auth: "true"` | SMTP relay account |

Trino, Polaris and MLflow, which the vanilla profile leaves off, each ask for keys of their own: `backend/ENV.md` names
them, and their pods name a missing one the way `graal-api` does.

With `--set api.saltKeyFrom=external`, the two `GRAAL_SECRETS_*SALT_KEY*` rows do not apply: the chart neither mounts nor requires them, and something else must give the root to `graal-api` (ADR 0142).

```sh
r() { openssl rand -hex 24; }
kubectl -n graal create secret generic graal-secrets \
  --from-literal=KEYCLOAK_ADMIN_USERNAME=admin \
  --from-literal=KEYCLOAK_ADMIN_PASSWORD="$(r)" \
  --from-literal=PLATFORM_ADMIN_PASSWORD="$(r)" \
  --from-literal=GRAAL_INTERNAL_CLIENT_SECRET="$(r)" \
  --from-literal=GRAAL_SEED_CLIENT_SECRET="$(r)" \
  --from-literal=KEYCLOAK_FEDERATED_CLIENT_SECRET="$(r)" \
  --from-literal=S3_ADMIN_ACCESS_KEY_ID='<S3 admin account>' \
  --from-literal=S3_ADMIN_SECRET_ACCESS_KEY='<S3 admin secret>' \
  --from-literal=GRAAL_SECRETS_SALT_KEY="$(openssl rand -hex 16)" \
  --from-literal=ALTCHA_HMAC_KEY="$(r)" \
  --from-literal=WORKSPACE_SESSION_KEY="$(openssl rand -base64 32)"
```

A missing required key (or one equal to the string `<no value>`) **stops** the `graal-api` pod in
`Init:Error`: the `preflight-secrets` init container names it in its log
(`kubectl -n graal logs deploy/graal-api -c preflight-secrets`), without ever printing its value. It says the same when
the Secret itself is missing.

### 4.3 The PostgreSQL database and its two Secrets

On your PostgreSQL server (≥ 15):

```sql
CREATE ROLE graal LOGIN PASSWORD '<graal password>';
CREATE DATABASE graal OWNER graal;
CREATE ROLE keycloak LOGIN PASSWORD '<keycloak password>';
CREATE DATABASE keycloak OWNER keycloak;
```

`graal-api` creates its own schemas (Liquibase) on first start: the `graal` role must **own**
its database. Then:

```sh
kubectl -n graal create secret generic graal-db-graal \
  --from-literal=username=graal --from-literal=password='<graal password>'
kubectl -n graal create secret generic graal-db-keycloak \
  --from-literal=username=keycloak --from-literal=password='<keycloak password>'
```

In the values: `database.external.host`, `port`, `sslMode` (`require` or `verify-full` for a
managed database, `disable` only for an in-cluster PostgreSQL without TLS) on the `deploy/graal` side;
`global.graal.database.external.host`, `port`, `jdbcParams` (e.g. `sslmode=require`) on the
`deploy/keycloak` side.

### 4.4 The TLS certificate

**Without cert-manager** — one Secret covering both hosts (SAN or wildcard certificate):

```sh
kubectl -n graal create secret tls graal-tls --cert=fullchain.pem --key=privkey.pem
```

**With cert-manager** (optional) — in both values files:
`ingress.tls.certManager.enabled: true`, `issuerKind: Issuer` or `ClusterIssuer`, and `tlsIssuer: <name>`;
cert-manager then writes the Secrets itself (`ingress.tls.secretName` empty on the `deploy/graal` side: one
Secret per host, `graal-app-certificate-secret`; `tlsSecretName` on the `deploy/keycloak` side).

## 5. Install

```sh
cp deploy/graal/values-vanilla.example.yaml    graal.values.yaml
cp deploy/keycloak/values-vanilla.example.yaml keycloak.values.yaml
# Edit both: domain, ingress class, PostgreSQL host, Secret names,
# `api.ingressNamespace` (namespace of YOUR controller), `console.env.hostingLabel`
# (the ACTUAL hosting location, shown to users).

# The keycloakx subchart is VENDORED (deploy/keycloak/charts/keycloakx-7.3.2.tgz):
# no `helm dependency build`, no access to a chart repository.
helm upgrade --install graal-keycloak deploy/keycloak -n graal -f keycloak.values.yaml

helm upgrade --install graal deploy/graal -n graal -f graal.values.yaml \
  --set-string api.image.tag=<SHA> \
  --set-string lowcode.image.tag=<SHA> \
  --set-string console.image.tag=<SHA>
```

**From a published release** (`vX.Y.Z`, `.github/workflows/release.yml`): the OCI charts already carry
the public registry and the digest of every image; there is no tag to pass and no registry credentials
(`imagePullSecrets: []`, `keycloakx.imagePullSecrets: []`).

```sh
helm upgrade --install graal-keycloak oci://ghcr.io/graalsystems/charts/graal-keycloak --version X.Y.Z \
  -n graal -f keycloak.values.yaml
helm upgrade --install graal oci://ghcr.io/graalsystems/charts/graal --version X.Y.Z \
  -n graal -f graal.values.yaml
# Every image is signed (cosign, keyless) by the repository's release workflow:
cosign verify ghcr.io/graalsystems/graal/graal-api:X.Y.Z \
  --certificate-identity "https://github.com/graalsystems/lacydon/.github/workflows/release.yml@refs/tags/vX.Y.Z" \
  --certificate-oidc-issuer https://token.actions.githubusercontent.com
```

When installing from source, the tags are **mandatory** (there is no fallback to `latest`: rendering fails without them). The vendor
provides the SHAs of the delivered version. An internal mirror is declared with `<component>.image.repository`
(and `keycloakx.image.repository`).

**Databases on a private address.** graal-api refuses to connect to a private address until you open its range. The chart has no
value of its own for this: like any setting of `backend/ENV.md` in that case, it goes through `api.extraEnv`. A range that contains
the pods and services of your cluster, such as `10.0.0.0/8`, does not open those: tell the chart which they are
(`api.kerberos.clusterCidrs`, by default the ranges of k3s and RKE2).

```yaml
api:
  extraEnv:
    GRAAL_CONNECTIONS_ALLOWED_CIDRS: "10.20.0.0/16,192.168.10.0/24"
```

Keep the two files aligned: `domain` (graal) ↔ `hostname`, `urls.*`,
`global.graal.identityUrl` (keycloak). Keycloak bakes the scheme and host of its public URL into
the token issuer; a mismatch yields a 401 with no visible cause on the API side.

## 6. Verify

```sh
kubectl -n graal get pods                       # 4 pods 1/1 Ready: graal-api, graal-lowcode, graal-console, graal-keycloak-0
kubectl -n graal get ingress                    # graal-app-ingress (app.<domain>), graal-keycloak-ingress (identity.<domain>)
kubectl -n graal logs deploy/graal-api -c preflight-secrets   # "the 10 required keys are present"

kubectl -n graal port-forward svc/graal-api-svc 8088:80 &
curl -s -o /dev/null -w '%{http_code}\n' http://127.0.0.1:8088/actuator/health          # 200

curl -s -o /dev/null -w '%{http_code}\n' https://app.<domain>/                          # 200 (console)
curl -s -o /dev/null -w '%{http_code}\n' "https://app.<domain>/api/v1/tenants/graal-admin?attribute=realm"  # 200
curl -s -o /dev/null -w '%{http_code}\n' https://app.<domain>/api/v1/tenants            # 401 (private route)
curl -s -o /dev/null -w '%{http_code}\n' https://identity.<domain>/                     # 404 (root not routed)
curl -s https://identity.<domain>/realms/admin/.well-known/openid-configuration | grep -o '"issuer":"[^"]*"'

kubectl auth can-i create jobs.batch -n graal-run --as=system:serviceaccount:graal:graal-api   # yes
kubectl auth can-i create pods       -n graal     --as=system:serviceaccount:graal:graal-api   # no
```

Measured on 2026-10-02 on the proof cluster: all four pods `Ready`, `/actuator/health` **200**
(`r2dbc`, `readinessState`, `livenessState`, `diskSpace`, `ssl`: `UP`), console **200** (`<title>graal</title>`,
`/env.js` pointing to `https://identity.<domain>`), public lookup **200**, private route **401**,
`http://` → **308** to `https://`, identity root **404**, issuer
`https://identity.<domain>/realms/admin`, permissions `yes` / `no` as above.

The first sign-in uses `platform-admin` (password `PLATFORM_ADMIN_PASSWORD`) on
`https://app.<domain>/`.

## 7. Uninstall

```sh
helm uninstall graal          -n graal
helm uninstall graal-keycloak -n graal
kubectl delete -f deploy/install/graal-run-rbac.yaml              # cluster administrator
kubectl -n graal delete secret graal-secrets graal-db-graal graal-db-keycloak graal-tls graal-registry --ignore-not-found
kubectl delete namespace graal-run graal                          # also takes any remaining executions with it
```

The data stays in **your** PostgreSQL (`DROP DATABASE graal; DROP DATABASE keycloak;` and the
two roles, if you want to erase everything) and in the tenants' object storage. Keep
`GRAAL_SECRETS_SALT_KEY` as long as that data exists: without it, the tenant secrets it
contains cannot be read.

## 8. What the 2026-10-02 proof does not verify

| # | Item | Why |
|---|---|---|
| 1 | Creating a tenant, running a job in `graal-run`, workspaces | no S3 storage on the proof cluster and no runtime images loaded; the proof stops at installation |
| 2 | Network isolation of executions | kindnet does not enforce NetworkPolicy; to be verified on a CNI that does (Cilium, Calico) |
| 3 | OIDC sign-in in a browser | the console is served and OIDC discovery responds, but no sign-in journey was run |
| 4 | Controllers other than ingress-nginx | not tested; see the callout in §1 for the settings to reproduce |
| 5 | cert-manager with the vanilla profile (`issuerKind: ClusterIssuer`) | rendered and checked by `deploy/check-charts.sh`, not applied to a cluster |
| 6 | Public website, MCP server, MLflow | turned off in the vanilla profile (`enabled: false`); they render with `ingress.kind: ingress`, but have not been installed |

## 9. High availability (two replicas)

Both sample profiles install **one** replica of each component: that is what fits on a
trial cluster. In production, move to two:

```yaml
# graal.values.yaml
api:
  replicaCount: 2          # PodDisruptionBudget (maxUnavailable 1) rendered from 2 up
# keycloak.values.yaml
keycloakx:
  replicas: 2
  podDisruptionBudget:
    maxUnavailable: 1      # rejected at render time below two replicas (templates/guard-ha.yaml)
```

Keycloak's distributed cache (Infinispan, `KC_CACHE_STACK=jdbc-ping`) discovers its members **through the
database**: no permission on the Kubernetes API and no extra Service is needed. The Keycloak pods only need
to reach one another over TCP **7800** and **57800** (a "default-deny" NetworkPolicy must let
intra-namespace traffic through). The anti-affinity is **soft**: two replicas fit on a single-node
cluster. Proven on k3d on 2026-10-10 (`dev/k3d/platform/checks/keycloak-two-replicas.sh`): a
two-member cluster view, eviction of one pod accepted and of the second refused (PDB), **0 failures out of 344**
token requests and sign-ins through the ingress while both pods were being replaced, and a
`refresh_token` obtained before the evictions still accepted afterwards.

> ⚠️ **Going from 1 to 2 replicas on a SINGLE-node cluster**: the existing Keycloak pod still carries
> the subchart's REQUIRED anti-affinity (before 2026-10-10); the second replica stays `Pending`
> ("didn't satisfy existing pods anti-affinity rules") and the StatefulSet does not update the old pod
> until the new one is ready. Delete `graal-keycloak-0` once: it comes back with
> the new rule. Not applicable to a multi-node cluster.

## 10. OpenShift (`restricted-v2` SCC, arbitrary UID)

OpenShift itself assigns a UID and an fsGroup taken from the namespace's range, and **rejects** a pod
that sets its own (`runAsUser: 10001` is out of range). The OpenShift overlays remove those fields;
runAsNonRoot, seccomp `RuntimeDefault`, `drop: [ALL]` and `allowPrivilegeEscalation: false` remain.

```sh
helm upgrade --install graal-keycloak deploy/keycloak -n graal \
  -f keycloak.values.yaml -f deploy/keycloak/values-openshift.example.yaml
helm upgrade --install graal deploy/graal -n graal \
  -f graal.values.yaml -f deploy/graal/values-openshift.example.yaml --set-string api.image.tag=<SHA> …
```

| What the overlay does | Why |
|---|---|
| `podSecurity.assignIds: false` (graal) | omits runAsUser / runAsGroup / fsGroup from **all** pods (API, console, low-code, MCP, website, MLflow, Trino) |
| `keycloakx.podSecurityContext.runAsUser: null` (keycloak) | Keycloak's uid is set at pod level precisely so that an overlay can remove it: a `null` does NOT remove a subchart's default value (Helm 3.16, measured) |
| `ingress.className: openshift-default`, annotation `haproxy.router.openshift.io/timeout: 3600s` | OpenShift converts the Ingress into a Route; the long timeout is for the `/api` SSE stream |

The images run under an arbitrary UID and **GID 0**: files owned `10001:0`, writable paths set with
`chmod g=u`, `HOME` defined (`runtime-images/README.md`, "Arbitrary UID"). The OpenShift profile is
rendered and checked by `deploy/check-charts.sh` (`check-rendered.py --without-identities` rejects any
pinned identity).

**Proven on k3d on 2026-10-10** (`dev/k3d/platform/checks/openshift-arbitrary-uid.sh`, UID drawn:
1000700000, PSA `restricted` namespace, `restricted-v2` admission emulated by a Helm post-renderer):
the vanilla rendering is rejected (12 out-of-range identities), the OpenShift rendering passes; Keycloak, graal-api,
the console, the low-code engine and the MCP server are `Ready` under that UID (`id` = `1000700000:0`); a job from
the python image writes to `/workspace`, `$HOME` and `/tmp`; the python image from before the convention fails
(`PermissionError` on `$HOME`).

**Proven on a REAL OpenShift on 2026-10-11** (`dev/smoke/openshift-microshift.sh`, **14 green / 0
red**): MicroShift 4.20 (OKD, bootc image `ghcr.io/microshift-io/microshift`, Kubernetes 1.33.5)
started in a privileged Docker container, both charts installed with the overlays above,
**without a post-renderer** — OpenShift's SCC admission is the judge. The vanilla Deployment is rejected
("`.containers[0].runAsUser: Invalid value: 10001: must be in the ranges: [1000180000, 1000189999]`");
the OpenShift rendering is admitted under `openshift.io/scc: restricted-v2`, with the UID OpenShift drew
from the namespace's range; Keycloak, graal-api (Liquibase on a PostgreSQL in the namespace), the
console, the low-code engine and the MCP server are `Ready` (`id` = `<uid>:0`); the Ingresses are converted into
Routes **admitted by the router**, which serves `/env.js`, the API's public lookup and Keycloak's OIDC
discovery over HTTPS; a job from the python image is `Complete` under restricted-v2, while the image from before the
convention is `Failed` (`PermissionError`).

> ⚠️ **The ingress class is not the same everywhere**: `openshift-default` on OpenShift (created by
> the ingress operator for the default IngressController), **`openshift-ingress` on MicroShift**
> (measured). Take the one belonging to the `openshift.io/ingress-to-route` controller:
> `kubectl get ingressclass -o custom-columns=NAME:.metadata.name,CTRL:.spec.controller`, and set it
> in `ingress.className` in both charts.

Not verified: a full OpenShift cluster (multi-node OCP/OKD, range quotas, operators) —
MicroShift provides its SCC admission, router and UID assignment, not the rest; RStudio and
Hadoop/Spark (user name required by `getpwuid`) not exercised; runs created BY graal-api in
`graal-run` (the MicroShift namespace has neither S3 nor scheduling permissions: the python job is applied
directly).

## 11. Air-gapped installation (no outbound access)

`deploy/airgap/` — full instructions: [`deploy/airgap/README.md`](deploy/airgap/README.md).
On the connected workstation, `bundle.sh` renders the charts with YOUR values, derives every image from them (containers,
init containers, job runtime images), exports them and writes `manifest.tsv` + `SHA256SUMS`. On
site, `install.sh --step push` verifies the checksums, pushes to your registry, reads the digests back
and writes the overlay (`global.imageRegistry`, tag and digest of each component); `--step helm`
installs both charts. No access to Harbor, Docker Hub, quay.io or any chart repository.

## 12. A tenant's custom domain (white label)

A tenant can serve the console under ITS OWN hostname (`console.client.example`) instead of
`app.<domain>`. Three actions, in this order — the first two belong to the operator:

1. **DNS** (operator or customer): a record `CNAME console.client.example → app.<domain>`
   (or an `A` record to the ingress address). Without it, neither the certificate nor the console responds.
2. **Chart** (operator): declare the host in the `deploy/graal` values, then `helm upgrade`:

   ```yaml
   # graal.values.yaml
   customDomains:
     - host: console.client.example
       # tlsSecretName: ""   # empty = certificate requested from cert-manager (Issuer `tlsIssuer`)
   ```

   For each domain, the chart renders a `VirtualServer` (or an `Ingress` entry, depending on
   `graal.ingressKind`) that carries **exactly** the routes of the application host (`/api`, `/push`,
   the console) and, if cert-manager is present (`ingress.tls.certManager.enabled`), the certificate
   request to the `tlsIssuer` Issuer — HTTP-01 or DNS-01 depending on that Issuer: the customer's domain
   must be reachable by one or the other.

   **Without cert-manager**: create a TLS Secret yourself in the `graal` namespace (the customer's
   certificate, or one issued by your CA) and name it:

   ```sh
   kubectl -n graal create secret tls console-client-example-tls \
     --cert=fullchain.pem --key=privkey.pem
   ```
   ```yaml
   customDomains:
     - host: console.client.example
       tlsSecretName: console-client-example-tls
   ```

   Renewal is then your responsibility (the chart never creates a Secret, rule 4 of the repository).
3. **Console** (tenant administrator): "White label" → "Custom domain"
   (`PATCH /api/v1/style`, key `custom_domain`). graal checks the name (DNS hostname, no scheme, no
   port, no wildcard), rejects a domain already taken by another tenant (`400 STYLE_INVALID`), then
   **adds `https://<domain>/*` to the redirect URIs and `https://<domain>` to the web origins of the
   `graal-ui` client in the tenant's realm** BEFORE writing: if Keycloak refuses, nothing is written. Changing
   the domain removes the old one from the redirects; clearing the field removes it.

On this domain, the console picks the right tenant by itself: `GET /api/v1/domains/<host>`
(public, like the `?attribute=realm` lookup) returns `{id, realm, domain}`, and the home page leads there
without going through the organization picker. A domain declared in the console but missing from the chart
is served by nobody (the ingress does not know it); a domain in the chart that nobody has declared
opens the ordinary console (organization picker).

**Branding before sign-in.** The same lookup also returns `brand` (`brand_name`, `primary_color`, `logo_url`),
and the console applies it before its first render: color, tab title, favicon, logo and name on the sign-in
page. The logo is **uploaded** in "White label" (PNG or SVG, 256 KiB): it is served by the console
itself (`/api/v1/brand/<id>/logo`, a public route on the same host), so the `img-src 'self'` CSP is not
changed. An https `logo_url` on another host is still accepted but is not displayed. No extra chart
configuration: the domain's VirtualServer already exposes `/api`. The Keycloak page theme remains `login_theme`.

## 13. Observability (optional)

graal **requires** neither Prometheus, nor Grafana, nor a collector: without them it starts and serves just the same.
What it always exposes: `/actuator/prometheus` (graal-api), `/metrics` (low-code engine,
port `http`), the MCP server's `/metrics` on a separate port (`mcp.metrics.port`, if set),
and OpenTelemetry traces that are **exported only** if a collector is given
(`api.otel.endpoint`, OTLP/HTTP root).

### 13.1 On a workstation (docker compose)

A single image, **`grafana/otel-lgtm`** (Grafana, Prometheus, Tempo, Loki, Pyroscope and an
OpenTelemetry collector), pinned in `dev/compose.yaml` by tag and digest (0.35.0). Expect
**~0.9 GB to download and 2.7 GB on disk**; it is pulled only if you ask for it. The packaging
is under the Apache-2.0 license; the Grafana, Loki and Tempo it contains are under AGPL-3.0 — of no
consequence for local use, but this is a **development** tool, never a shipped component.

To enable it — two lines to uncomment in `dev/.env` (template: `dev/.env.example`):

```sh
COMPOSE_PROFILES=observability
GRAAL_OTEL_EXPORTER_OTLP_ENDPOINT=http://localhost:4318   # + GRAAL_OTEL_TRACES_SAMPLER_RATIO=1.0
```

or, as a one-off, without changing anything: `docker compose -f dev/compose.yaml --profile observability up -d lgtm`.
Ports are published on `127.0.0.1` and can be overridden: Grafana `GRAAL_GRAFANA_PORT` (3000), OTLP
`GRAAL_OTLP_GRPC_PORT` (4317) and `GRAAL_OTLP_HTTP_PORT` (4318). Grafana runs with anonymous
administrator access (the image's default): do not publish these ports anywhere but the loopback interface.

What you see there (`http://localhost:3000`, folder **graal**):

| Dashboard | Content |
|---|---|
| graal — platform | API: throughput, share of 5xx (excluding 501 `feature_disabled`), p95 per route, R2DBC pool, JVM; coordination (leader, watches, Kubernetes API); audit, usage metering; low-code engine |
| graal — runs | runs started / finished by status, duration and wait, failures by type; workflows; notifications; LLMs and agents; MCP tool calls |

The collector scrapes graal-api (`host.docker.internal:8080`), low-code (`:8000`) and MCP
(`:9464`) running on the host (`GRAAL_OBS_*_TARGET` for other addresses; MCP must listen on
all interfaces: `GRAAL_MCP_HOST=0.0.0.0`). Traces land in Tempo (Explore).
Some panels stay empty as long as the corresponding metric is not emitted: that is expected.

The dashboards are **the chart's own files** (`deploy/graal/dashboards/*.json`), mounted
read-only: what you see on your workstation is what the chart ships to a cluster.

On the development k3d: `dev/lock.sh stack-a 25m -- dev/k3d/observability/up.sh` deploys the
same image and the same files in a `graal-observability` namespace (`--down` to remove it).

### 13.2 On Kubernetes: your Prometheus and your Grafana, or nothing

The chart deploys **no** observability component. All it can do is register with the ones
you already have — each object behind a flag, all turned off in
`values-vanilla.example.yaml`:

| You have | `deploy/graal` values | What is rendered |
|---|---|---|
| Prometheus Operator (kube-prometheus-stack…) | `monitoring.podMonitor.enabled: true` (+ the `labels` its `podMonitorSelector` expects) | one `PodMonitor` per component: API, low-code, MCP |
| … and its rules | `monitoring.rules.enabled: true`, `monitoring.rules.kind: PrometheusRule` (+ the `ruleSelector`'s `labels`) | the `graal-*` alerts (`deploy/graal/observability/rules.yaml`), each with its `runbook_url` pointing to `docs/runbooks/observability.md` |
| VictoriaMetrics operator | `{api,lowcode,mcp}.metrics.podScrape.enabled: true`; `monitoring.rules.kind: VMRule` | `VMPodScrape` objects; rules as `VMRule` |
| Grafana with the dashboard sidecar | `dashboards.enabled: true` (`label`, `labelValue`, `folderAnnotation`, `folder` to match your sidecar) | one ConfigMap per dashboard |
| An OpenTelemetry collector | `api.otel.endpoint: http://<collector>:4318` | nothing: graal-api exports its traces |
| None of the above | nothing | nothing — the scrape endpoints are still served, nobody reads them |

Your network policy must let your metrics collector reach the pod ports
(graal-api: `http`, or `management` when it is separate; low-code: 8000; MCP: 9464).

