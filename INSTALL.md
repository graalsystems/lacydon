# Installer graal (Lacydon) sur un Kubernetes standard

Lacydon est le nom du cœur open source de graal Data Platform ; les charts, images et commandes gardent leurs noms `graal-*` et `graalctl`.

Ce guide installe graal **hors de la plateforme de l'exploitant**, sur n'importe quel cluster Kubernetes
conforme, avec les charts de `deploy/` et leur profil **vanilla**. Il ne suppose ni opérateur
PostgreSQL Zalando, ni contrôleur NGINX Inc. (CRD `VirtualServer`), ni Kyverno, ni cert-manager, ni
opérateur Infisical, ni StorageClass `local-path`.

Il a été joué de bout en bout le **2026-10-02** sur un cluster **kind v0.30.0 (Kubernetes 1.34.0)**,
StorageClass `standard`, contrôleur **ingress-nginx 1.15.1** (chart 4.15.1), PostgreSQL 17 nu, sans
aucune des CRD citées : les 4 pods `Ready`, `/actuator/health` à 200, la console servie en HTTPS par
l'Ingress (§6). Ce qui n'a **pas** été vérifié est listé au §8.

| Fichier | Rôle |
|---|---|
| `deploy/graal/values-vanilla.example.yaml` | valeurs d'exemple du chart applicatif (API, moteur low-code, console) |
| `deploy/keycloak/values-vanilla.example.yaml` | valeurs d'exemple du chart d'identité (Keycloak dédié, realm `admin`) |
| `deploy/install/graal-run-rbac.yaml` | le droit de `graal-api` sur le namespace d'exécution — **à appliquer par l'administrateur du cluster** |
| `deploy/graal/values-openshift.example.yaml`, `deploy/keycloak/values-openshift.example.yaml` | surcouches **OpenShift** (SCC `restricted-v2`, UID arbitraire), à empiler sur le profil vanilla (§10) |
| `deploy/airgap/` | installation **hors ligne** : `bundle.sh` (charts + images + manifeste de digests), `install.sh` (registre local, surcouche des images) — §11 |
| `docs/guides/sso-windows-mono-locataire.md` | SSO Windows par Kerberos (SPNEGO) de Keycloak, installation mono-locataire seulement : réglage `global.graal.kerberos` du chart (`deploy/keycloak/values-kerberos.example.yaml`), keytab, `krb5.conf`, navigateurs, risques (parcours **prouvé au banc Docker contre Samba AD** le 2026-11-26, `dev/smoke/sso-spnego.sh` ; AD Windows et navigateurs réels non joués) |
| `deploy/check-charts.sh` | contrôle des charts ; il rend et vérifie les profils vanilla ET OpenShift à chaque passage |

`deploy/postgres` (le CR Zalando) **n'est pas utilisé** dans ce profil : la base est fournie par vous.

---

## 1. Prérequis

| Prérequis | Exigé | Testé le 2026-10-02 | Installation de référence (pour comparaison) |
|---|---|---|---|
| Kubernetes | ≥ 1.29 (Ingress `networking.k8s.io/v1`, Pod Security Admission) | kind, 1.34.0 | k3s 1.31 |
| Pod Security Admission | les deux namespaces en `restricted` (§2) ; tous les pods des charts y sont conformes | oui | idem + Kyverno |
| Contrôleur d'ingress | un contrôleur `networking.k8s.io/v1` et son `IngressClass` | ingress-nginx 1.15.1 | NGINX Inc. (`VirtualServer`) |
| Certificats TLS | un Secret `kubernetes.io/tls` couvrant `app.<domaine>` et `identity.<domaine>` — **ou** cert-manager (facultatif) | Secret auto-signé fourni | cert-manager, Issuer namespacé dns01 |
| PostgreSQL | ≥ 15, deux bases (`graal`, `keycloak`) et deux rôles propriétaires (§4.3) | PostgreSQL 17 (StatefulSet nu) | opérateur Zalando |
| StorageClass | **aucune** pour les charts graal (ils ne créent aucun PVC) ; celle de votre PostgreSQL | `standard` (pour PostgreSQL) | `local-path` |
| Secrets applicatifs | un Secret Kubernetes créé par vous (§4.2) — kubectl, sealed-secrets, external-secrets, Vault… | `kubectl create secret` | opérateur Infisical |
| Registre d'images | **`global.imageRegistry` obligatoire** (aucun défaut) : le registre qui sert les images de graal — celui que l'éditeur vous indique, avec ses identifiants, ou **votre** miroir (§11). Les références du chart lui sont relatives, runtime compris ; Keycloak : `keycloakx.image.repository` complet | images chargées par `kind load` | robot Harbor |
| CRD, droits de cluster | **aucune CRD** et **aucun objet cluster-scoped** rendus par le profil vanilla ; `graal-api` n'a aucun droit de cluster (§3) — prouvé sur k3d le 2026-10-10 (`dev/k3d/platform/checks/sans-crd-ni-cluster-admin.sh`) | — | idem |
| Helm | ≥ 3.14 | 3.x | ArgoCD |
| Ressources (namespace `graal`, hors PostgreSQL) | limites 3,7 CPU / 4,1 Gi ; requêtes 0,93 CPU / 2,0 Gi (`deploy/check-quota.py` sur le rendu vanilla) — plus ce que consomment les exécutions dans `graal-run` | — | quota 8 CPU / 16 Gi |
| CNI appliquant les NetworkPolicy | **recommandé** : `graal-api` pose une NetworkPolicy par exécution dans `graal-run` (isolement entre exécutions) | kindnet (ne les applique pas — §8) | Cilium |
| Stockage objet S3 | pour **créer un locataire** (pas pour démarrer) : MinIO, Ceph RGW, SeaweedFS… | non | Ceph RGW |
| Relais SMTP | facultatif | non | SendGrid |

> **ingress-nginx** est le contrôleur testé. Le projet communautaire a annoncé sa mise à la retraite
> (blog Kubernetes, « Ingress NGINX Retirement », 2025-11-11) : vérifier son statut avant de le
> retenir. Le profil `ingress` fonctionne avec tout autre contrôleur, à condition de reproduire par
> `ingress.annotations` les quatre réglages décrits en tête de `deploy/graal/templates/ingress.yaml`
> (délai de 3600 s sur `/api`, pas de plafond de corps, pas de mise en tampon du flux SSE, redirection
> HTTP → HTTPS).

## 2. Les deux namespaces

| Namespace | Ce qui y vit | Qui y écrit |
|---|---|---|
| `graal` | l'API, le moteur low-code, la console, Keycloak, les Secrets que vous fournissez | `helm` (vous) |
| `graal-run` | les exécutions des utilisateurs (Jobs, espaces de travail) | **`graal-api` seul**, à l'exécution, par le droit du §3. Aucun chart n'y pose rien, et vous n'y mettez **aucun** Secret : le code des utilisateurs y tourne |

Les noms sont figés par les charts (`namespace: graal`, `wiring.runNamespace: graal-run`).

```sh
for ns in graal graal-run; do
  kubectl create namespace "$ns"
  kubectl label namespace "$ns" \
    pod-security.kubernetes.io/enforce=restricted \
    pod-security.kubernetes.io/enforce-version=latest
done
```

Recommandé (non fourni ici, parce que propre à votre réseau) : un `ResourceQuota` et une
NetworkPolicy « default-deny » sur `graal-run`, autorisant la sortie vers `graal-api` (port 8080) et
le DNS.

## 3. Le droit de `graal-api` sur `graal-run` (administrateur du cluster)

`graal-api` crée les Jobs, Deployments, Services, ConfigMaps, Secrets et NetworkPolicy des
exécutions **dans `graal-run`**. Ce droit est un `Role` dans `graal-run` lié au ServiceAccount
`graal/graal-api` : la liaison **traverse** les namespaces, c'est donc à l'administrateur du cluster
de l'accorder, pas aux charts (qui ne rendent ni Role ni RoleBinding).

```sh
kubectl apply -f deploy/install/graal-run-rbac.yaml
```

Le fichier pose trois objets : le ServiceAccount `graal-runner` (porté par les exécutions, jeton non
monté), le Role `graal-scheduler` et son RoleBinding. Chaque règle y est commentée. Ce qu'il **n'ouvre
pas** : aucun joker, rien sur `roles`/`rolebindings`, ni `exec` ni `attach`, rien hors de `graal-run`.
Ce qu'il **ouvre et qu'il faut savoir** : `get secrets` vaut pour tout `graal-run`.

C'est une copie fidèle du chart que l'exploitant de référence applique ;
`deploy/check-charts.sh` vérifie qu'elle n'en a pas dérivé.

## 4. Les Secrets que vous fournissez (namespace `graal`)

Aucun chart ne crée de Secret. Les noms ci-dessous sont ceux des fichiers d'exemple ; s'ils changent,
les changer aux deux endroits (valeurs du chart et commande).

### 4.1 Accès au registre

```sh
kubectl -n graal create secret docker-registry graal-registry \
  --docker-server=<l'hôte de global.imageRegistry> \
  --docker-username='<robot fourni par l éditeur>' --docker-password='<jeton>'
```

Avec un miroir accessible sans identifiants : `imagePullSecrets: []` (et `keycloakx.imagePullSecrets: []`).

### 4.2 Le Secret applicatif (`existingSecret`)

Lu par `deploy/graal` **et** par `deploy/keycloak` (c'est le même Secret). Les noms de clés sont ceux
de `backend/ENV.md`.

| Clé | Obligatoire | Sens |
|---|---|---|
| `KEYCLOAK_ADMIN_USERNAME`, `KEYCLOAK_ADMIN_PASSWORD` | oui | compte d'amorçage du realm `master` de Keycloak, **et** compte avec lequel `graal-api` crée les realms des locataires |
| `PLATFORM_ADMIN_PASSWORD` | oui | mot de passe de `platform-admin`, l'utilisateur d'administration de graal (realm `admin`) |
| `GRAAL_INTERNAL_CLIENT_SECRET` | oui | secret du client machine `graal-internal` (appels internes) |
| `GRAAL_SEED_CLIENT_SECRET` | oui | secret du client `graal-seed` (créé seulement si `realm.seedClients: true`) |
| `KEYCLOAK_FEDERATED_CLIENT_SECRET` | oui | secret du client de fédération des realms tenants |
| `S3_ADMIN_ACCESS_KEY_ID`, `S3_ADMIN_SECRET_ACCESS_KEY` | oui | compte d'administration du stockage objet (création des buckets des locataires) |
| `GRAAL_SECRETS_SALT_KEY` | oui — **ne se change que par rotation** | clé racine du chiffrement des secrets des locataires (≥ 32 caractères). La REMPLACER sans rotation rend illisible tout ce qui a été scellé : la générer une fois, la sauvegarder hors du cluster, et ne la changer qu'en gardant l'ancienne dans `GRAAL_SECRETS_PREVIOUS_SALT_KEYS` jusqu'à la fin de la rotation (ADR 0039) |
| `GRAAL_SECRETS_PREVIOUS_SALT_KEYS` | non | racines PRÉCÉDENTES de `GRAAL_SECRETS_SALT_KEY`, séparées par des virgules, le temps d'une rotation (ADR 0039, format `enc:v2`) : retirées quand `GET /secrets-rotation` rend `complete: true`. Absente = aucune rotation en cours |
| `KEYCLOAK_PROXY_COOKIE_SECRET` | non | clé de session des espaces de travail (16, 24 ou 32 octets) |
| `KEYCLOAK_FEDERATED_CLIENT_ID` | non | identifiant du client de fédération |
| `SMTP_USERNAME`, `SMTP_PASSWORD` | si `api.smtp.auth: "true"` | compte du relais SMTP |

```sh
r() { openssl rand -hex 24; }
kubectl -n graal create secret generic graal-secrets \
  --from-literal=KEYCLOAK_ADMIN_USERNAME=admin \
  --from-literal=KEYCLOAK_ADMIN_PASSWORD="$(r)" \
  --from-literal=PLATFORM_ADMIN_PASSWORD="$(r)" \
  --from-literal=GRAAL_INTERNAL_CLIENT_SECRET="$(r)" \
  --from-literal=GRAAL_SEED_CLIENT_SECRET="$(r)" \
  --from-literal=KEYCLOAK_FEDERATED_CLIENT_SECRET="$(r)" \
  --from-literal=S3_ADMIN_ACCESS_KEY_ID='<compte admin S3>' \
  --from-literal=S3_ADMIN_SECRET_ACCESS_KEY='<secret admin S3>' \
  --from-literal=GRAAL_SECRETS_SALT_KEY="$(openssl rand -hex 16)" \
  --from-literal=KEYCLOAK_PROXY_COOKIE_SECRET="$(openssl rand -hex 16)"
```

Une clé obligatoire absente (ou égale à la chaîne `<no value>`) **arrête** le pod `graal-api` en
`Init:Error` : l'init-container `preflight-secrets` la nomme dans son journal
(`kubectl -n graal logs deploy/graal-api -c preflight-secrets`), sans jamais en afficher la valeur.

### 4.3 La base PostgreSQL et ses deux Secrets

Sur votre serveur PostgreSQL (≥ 15) :

```sql
CREATE ROLE graal LOGIN PASSWORD '<mot de passe graal>';
CREATE DATABASE graal OWNER graal;
CREATE ROLE keycloak LOGIN PASSWORD '<mot de passe keycloak>';
CREATE DATABASE keycloak OWNER keycloak;
```

`graal-api` crée lui-même ses schémas (Liquibase) au premier démarrage : le rôle `graal` doit être
**propriétaire** de sa base. Puis :

```sh
kubectl -n graal create secret generic graal-db-graal \
  --from-literal=username=graal --from-literal=password='<mot de passe graal>'
kubectl -n graal create secret generic graal-db-keycloak \
  --from-literal=username=keycloak --from-literal=password='<mot de passe keycloak>'
```

Dans les valeurs : `database.external.host`, `port`, `sslMode` (`require` ou `verify-full` pour une
base managée, `disable` seulement pour un PostgreSQL sans TLS dans le cluster) côté `deploy/graal` ;
`global.graal.database.external.host`, `port`, `jdbcParams` (ex. `sslmode=require`) côté
`deploy/keycloak`.

### 4.4 Le certificat TLS

**Sans cert-manager** — un Secret couvrant les deux hôtes (certificat SAN ou joker) :

```sh
kubectl -n graal create secret tls graal-tls --cert=fullchain.pem --key=privkey.pem
```

**Avec cert-manager** (facultatif) — dans les deux fichiers de valeurs :
`ingress.tls.certManager.enabled: true`, `issuerKind: Issuer` ou `ClusterIssuer`, et `tlsIssuer: <nom>` ;
cert-manager écrit alors lui-même les Secrets (`ingress.tls.secretName` vide côté `deploy/graal` : un
Secret par hôte, `graal-app-certificate-secret` ; `tlsSecretName` côté `deploy/keycloak`).

## 5. Installer

```sh
cp deploy/graal/values-vanilla.example.yaml    graal.values.yaml
cp deploy/keycloak/values-vanilla.example.yaml keycloak.values.yaml
# Éditer les deux : domaine, classe d'ingress, hôte PostgreSQL, noms des Secrets,
# `api.ingressNamespace` (namespace de VOTRE contrôleur), `console.env.hostingLabel`
# (le lieu RÉEL de l'hébergement, affiché aux utilisateurs).

# Le sous-chart keycloakx est VENDORÉ (deploy/keycloak/charts/keycloakx-7.3.2.tgz) :
# aucun `helm dependency build`, aucun accès à un dépôt de charts.
helm upgrade --install graal-keycloak deploy/keycloak -n graal -f keycloak.values.yaml

helm upgrade --install graal deploy/graal -n graal -f graal.values.yaml \
  --set-string api.image.tag=<SHA> \
  --set-string lowcode.image.tag=<SHA> \
  --set-string console.image.tag=<SHA>
```

**Depuis une release publiée** (`vX.Y.Z`, `.github/workflows/release.yml`) : les charts OCI ont déjà
le registre public et le digest de chaque image ; ni tag à passer, ni identifiants de registre
(`imagePullSecrets: []`, `keycloakx.imagePullSecrets: []`).

```sh
helm upgrade --install graal-keycloak oci://ghcr.io/graalsystems/charts/graal-keycloak --version X.Y.Z \
  -n graal -f keycloak.values.yaml
helm upgrade --install graal oci://ghcr.io/graalsystems/charts/graal --version X.Y.Z \
  -n graal -f graal.values.yaml
# Chaque image est signée (cosign, sans clé) par le workflow de release du dépôt :
cosign verify ghcr.io/graalsystems/graal/graal-api:X.Y.Z \
  --certificate-identity "https://github.com/graalsystems/lacydon/.github/workflows/release.yml@refs/tags/vX.Y.Z" \
  --certificate-oidc-issuer https://token.actions.githubusercontent.com
```

Depuis les sources, les tags sont **obligatoires** (aucun repli sur `latest` : le rendu échoue sans eux). L'éditeur
fournit les SHA de la version livrée. Un miroir interne se déclare par `<composant>.image.repository`
(et `keycloakx.image.repository`).

Alignement à tenir entre les deux fichiers : `domain` (graal) ↔ `hostname`, `urls.*`,
`global.graal.identityUrl` (keycloak). Keycloak fige le schéma et l'hôte de son URL publique dans
l'émetteur des jetons ; un écart donne un 401 sans cause visible côté API.

## 6. Vérifier

```sh
kubectl -n graal get pods                       # 4 pods 1/1 Ready : graal-api, graal-lowcode, graal-console, graal-keycloak-0
kubectl -n graal get ingress                    # graal-app-ingress (app.<domaine>), graal-keycloak-ingress (identity.<domaine>)
kubectl -n graal logs deploy/graal-api -c preflight-secrets   # « les 9 clés requises sont présentes »

kubectl -n graal port-forward svc/graal-api-svc 8088:80 &
curl -s -o /dev/null -w '%{http_code}\n' http://127.0.0.1:8088/actuator/health          # 200

curl -s -o /dev/null -w '%{http_code}\n' https://app.<domaine>/                          # 200 (console)
curl -s -o /dev/null -w '%{http_code}\n' "https://app.<domaine>/api/v1/tenants/graal-admin?attribute=realm"  # 200
curl -s -o /dev/null -w '%{http_code}\n' https://app.<domaine>/api/v1/tenants            # 401 (route privée)
curl -s -o /dev/null -w '%{http_code}\n' https://identity.<domaine>/                     # 404 (racine non routée)
curl -s https://identity.<domaine>/realms/admin/.well-known/openid-configuration | grep -o '"issuer":"[^"]*"'

kubectl auth can-i create jobs.batch -n graal-run --as=system:serviceaccount:graal:graal-api   # yes
kubectl auth can-i create pods       -n graal     --as=system:serviceaccount:graal:graal-api   # no
```

Mesuré le 2026-10-02 sur le cluster de preuve : les quatre pods `Ready`, `/actuator/health` **200**
(`r2dbc`, `readinessState`, `livenessState`, `diskSpace`, `ssl` : `UP`), console **200** (`<title>graal</title>`,
`/env.js` pointant `https://identity.<domaine>`), lookup public **200**, route privée **401**,
`http://` → **308** vers `https://`, racine d'identité **404**, émetteur
`https://identity.<domaine>/realms/admin`, droits `yes` / `no` comme ci-dessus.

La première connexion se fait avec `platform-admin` (mot de passe `PLATFORM_ADMIN_PASSWORD`) sur
`https://app.<domaine>/`.

## 7. Désinstaller

```sh
helm uninstall graal          -n graal
helm uninstall graal-keycloak -n graal
kubectl delete -f deploy/install/graal-run-rbac.yaml              # administrateur du cluster
kubectl -n graal delete secret graal-secrets graal-db-graal graal-db-keycloak graal-tls graal-registry --ignore-not-found
kubectl delete namespace graal-run graal                          # emporte aussi les exécutions restantes
```

Les données restent dans **votre** PostgreSQL (`DROP DATABASE graal; DROP DATABASE keycloak;` et les
deux rôles, si vous voulez tout effacer) et dans le stockage objet des locataires. Conserver
`GRAAL_SECRETS_SALT_KEY` tant que ces données existent : sans elle, les secrets des locataires qu'elles
contiennent sont illisibles.

## 8. Ce qui n'est pas vérifié par la preuve du 2026-10-02

| # | Point | Pourquoi |
|---|---|---|
| 1 | Création d'un locataire, exécution d'un job dans `graal-run`, espaces de travail | aucun stockage S3 sur le cluster de preuve, ni images de runtime chargées ; la preuve s'arrête à l'installation |
| 2 | Isolement réseau des exécutions | kindnet n'applique pas les NetworkPolicy ; à vérifier sur un CNI qui les applique (Cilium, Calico) |
| 3 | Connexion OIDC dans un navigateur | la console est servie et la découverte OIDC répond, mais aucun parcours de connexion n'a été joué |
| 4 | Contrôleurs autres qu'ingress-nginx | non testés ; voir l'encadré du §1 pour les réglages à reproduire |
| 5 | cert-manager en profil vanilla (`issuerKind: ClusterIssuer`) | rendu et contrôlé par `deploy/check-charts.sh`, pas appliqué sur un cluster |
| 6 | Site public, serveur MCP, MLflow | éteints dans le profil vanilla (`enabled: false`) ; ils se rendent avec `ingress.kind: ingress`, mais n'ont pas été installés |

## 9. Haute disponibilité (deux répliques)

Les deux profils d'exemple installent **une** réplique de chaque composant : c'est ce qui tient dans un
cluster d'essai. En production, passer à deux :

```yaml
# graal.values.yaml
api:
  replicaCount: 2          # PodDisruptionBudget (maxUnavailable 1) rendu à partir de 2
# keycloak.values.yaml
keycloakx:
  replicas: 2
  podDisruptionBudget:
    maxUnavailable: 1      # refusé au rendu à moins de deux répliques (templates/garde-ha.yaml)
```

Le cache distribué de Keycloak (Infinispan, `KC_CACHE_STACK=jdbc-ping`) découvre ses membres **par la
base** : ni droit sur l'API Kubernetes, ni Service à ajouter. Il faut seulement que les pods Keycloak
se joignent entre eux en TCP **7800** et **57800** (une NetworkPolicy « default-deny » doit laisser
passer l'intra-namespace). L'anti-affinité est **douce** : deux répliques tiennent sur un cluster à un
nœud. Prouvé sur k3d le 2026-10-10 (`dev/k3d/platform/checks/keycloak-deux-repliques.sh`) : vue de
cluster à deux membres, éviction d'un pod acceptée et du second refusée (PDB), **0 échec sur 344**
demandes de jeton et connexions à travers l'ingress pendant le remplacement des deux pods, et un
`refresh_token` obtenu avant les évictions encore accepté après.

> ⚠️ **Passage de 1 à 2 répliques sur un cluster à UN nœud** : le pod Keycloak existant porte encore
> l'anti-affinité REQUISE du sous-chart (avant 2026-10-10) ; la seconde réplique reste `Pending`
> (« didn't satisfy existing pods anti-affinity rules ») et le StatefulSet ne met pas l'ancien pod à
> jour tant que la nouvelle n'est pas prête. Supprimer une fois `graal-keycloak-0` : il revient avec
> la nouvelle règle. Sans objet sur un cluster à plusieurs nœuds.

## 10. OpenShift (SCC `restricted-v2`, UID arbitraire)

OpenShift attribue lui-même un UID et un fsGroup pris dans la plage du namespace, et **refuse** un pod
qui fixe le sien (`runAsUser: 10001` est hors plage). Les surcouches OpenShift retirent ces champs ;
runAsNonRoot, seccomp `RuntimeDefault`, `drop: [ALL]` et `allowPrivilegeEscalation: false` restent.

```sh
helm upgrade --install graal-keycloak deploy/keycloak -n graal \
  -f keycloak.values.yaml -f deploy/keycloak/values-openshift.example.yaml
helm upgrade --install graal deploy/graal -n graal \
  -f graal.values.yaml -f deploy/graal/values-openshift.example.yaml --set-string api.image.tag=<SHA> …
```

| Ce que fait la surcouche | Pourquoi |
|---|---|
| `podSecurity.assignIds: false` (graal) | omet runAsUser / runAsGroup / fsGroup de **tous** les pods (API, console, low-code, MCP, site, MLflow, Trino) |
| `keycloakx.podSecurityContext.runAsUser: null` (keycloak) | l'uid de Keycloak est posé au niveau du pod justement pour qu'une surcouche puisse le retirer : un `null` ne retire PAS une valeur par défaut d'un sous-chart (Helm 3.16, mesuré) |
| `ingress.className: openshift-default`, annotation `haproxy.router.openshift.io/timeout: 3600s` | OpenShift convertit l'Ingress en Route ; le délai long sert au flux SSE de `/api` |

Les images tournent sous un UID arbitraire et le **GID 0** : fichiers en `10001:0`, chemins inscriptibles
en `chmod g=u`, `HOME` posé (`runtime-images/README.md`, « UID arbitraire »). Le profil OpenShift est
rendu et contrôlé par `deploy/check-charts.sh` (`check-rendered.py --sans-identites` refuse toute
identité fixée).

**Prouvé sur k3d le 2026-10-10** (`dev/k3d/platform/checks/openshift-uid-arbitraire.sh`, UID tiré
1000700000, namespace PSA `restricted`, l'admission `restricted-v2` jouée par un post-renderer Helm) :
le rendu vanilla est refusé (12 identités hors plage), le rendu OpenShift passe ; Keycloak, graal-api,
la console, le moteur low-code et le serveur MCP `Ready` sous cet UID (`id` = `1000700000:0`) ; un job de
l'image python écrit dans `/workspace`, `$HOME` et `/tmp` ; l'image python d'avant la convention échoue
(`PermissionError` sur `$HOME`).

**Prouvé sur un VRAI OpenShift le 2026-10-11** (`dev/smoke/openshift-microshift.sh`, **14 verts / 0
rouge**) : MicroShift 4.20 (OKD, image bootc `ghcr.io/microshift-io/microshift`, Kubernetes 1.33.5)
démarré dans un conteneur Docker privilégié, les deux charts installés avec les surcouches ci-dessus,
**sans post-renderer** — c'est l'admission SCC d'OpenShift qui juge. Le Deployment vanilla est refusé
(« `.containers[0].runAsUser: Invalid value: 10001: must be in the ranges: [1000180000, 1000189999]` ») ;
le rendu OpenShift est admis sous `openshift.io/scc: restricted-v2`, avec l'UID qu'OpenShift a tiré
dans la plage du namespace ; Keycloak, graal-api (Liquibase sur un PostgreSQL du namespace), la
console, le moteur low-code et le serveur MCP `Ready` (`id` = `<uid>:0`) ; les Ingress convertis en
Routes **admises par le routeur**, qui sert `/env.js`, le lookup public de l'API et la découverte OIDC
de Keycloak en HTTPS ; un job de l'image python `Complete` sous restricted-v2, l'image d'avant la
convention `Failed` (`PermissionError`).

> ⚠️ **La classe d'ingress n'est pas la même partout** : `openshift-default` sur OpenShift (créée par
> l'opérateur d'ingress pour l'IngressController par défaut), **`openshift-ingress` sur MicroShift**
> (mesuré). Prendre celle du contrôleur `openshift.io/ingress-to-route` :
> `kubectl get ingressclass -o custom-columns=NOM:.metadata.name,CTRL:.spec.controller`, et la poser
> dans `ingress.className` des deux charts.

Non vérifié : un cluster OpenShift complet (OCP/OKD multi-nœuds, quotas de plage, opérateurs) —
MicroShift en porte l'admission SCC, le routeur et l'attribution d'UID, pas le reste ; RStudio et
Hadoop/Spark (nom d'utilisateur requis par `getpwuid`) non éprouvés ; les runs créés PAR graal-api dans
`graal-run` (le namespace de MicroShift n'a ni S3 ni droits d'ordonnancement : le job python est posé
directement).

## 11. Installation hors ligne (sans accès sortant)

`deploy/airgap/` — mode d'emploi complet : [`deploy/airgap/README.md`](deploy/airgap/README.md).
Côté poste connecté, `bundle.sh` rend les charts avec VOS valeurs, en déduit chaque image (conteneurs,
init-containers, images de runtime des jobs), les exporte et écrit `manifest.tsv` + `SHA256SUMS`. Côté
site, `install.sh --etape pousser` vérifie les empreintes, pousse dans votre registre, relit les digests
et écrit la surcouche (`global.imageRegistry`, tag et digest de chaque composant) ; `--etape helm`
installe les deux charts. Aucun accès à Harbor, Docker Hub, quay.io ni à un dépôt de charts.

## 12. Domaine personnalisé d'un locataire (marque blanche)

Un locataire peut servir la console sous SON nom d'hôte (`console.client.example`) au lieu de
`app.<domaine>`. Trois gestes, dans cet ordre — les deux premiers sont ceux de l'exploitant :

1. **DNS** (exploitant ou client) : un enregistrement `CNAME console.client.example → app.<domaine>`
   (ou un `A` vers l'adresse de l'ingress). Sans lui, ni le certificat ni la console ne répondent.
2. **Chart** (exploitant) : déclarer l'hôte dans les valeurs de `deploy/graal`, puis `helm upgrade` :

   ```yaml
   # graal.values.yaml
   customDomains:
     - host: console.client.example
       # tlsSecretName: ""   # vide = certificat demandé à cert-manager (Issuer `tlsIssuer`)
   ```

   Le chart rend, par domaine, un `VirtualServer` (ou une entrée d'`Ingress`, selon
   `graal.ingressKind`) qui reprend **exactement** les routes de l'hôte applicatif (`/api`, `/push`,
   la console) et, si cert-manager est présent (`ingress.tls.certManager.enabled`), la demande de
   certificat sur l'Issuer `tlsIssuer` — HTTP-01 ou DNS-01 selon cet Issuer : le domaine du client
   doit être joignable par l'un ou l'autre.

   **Sans cert-manager** : créer vous-même un Secret TLS dans le namespace `graal` (certificat du
   client, ou émis par votre AC) et le nommer :

   ```sh
   kubectl -n graal create secret tls console-client-example-tls \
     --cert=fullchain.pem --key=privkey.pem
   ```
   ```yaml
   customDomains:
     - host: console.client.example
       tlsSecretName: console-client-example-tls
   ```

   Le renouvellement est alors à votre charge (le chart ne crée jamais de Secret, règle 4 du dépôt).
3. **Console** (administrateur du locataire) : « Marque blanche » → « Domaine personnalisé »
   (`PATCH /api/v1/style`, clé `custom_domain`). graal vérifie le nom (nom d'hôte DNS, ni schéma, ni
   port, ni joker), refuse un domaine déjà pris par un autre locataire (`400 STYLE_INVALID`), puis
   **ajoute `https://<domaine>/*` aux redirections et `https://<domaine>` aux origines web du client
   `graal-ui` du realm du locataire**, AVANT d'écrire : si Keycloak refuse, rien n'est écrit. Changer
   de domaine retire l'ancien des redirections ; vider le champ le retire.

Sur ce domaine, la console se place d'elle-même sur le bon locataire : `GET /api/v1/domains/<hôte>`
(public, comme le lookup `?attribute=realm`) rend `{id, realm, domain}`, et la page d'accueil y mène
sans passer par le choix de l'organisation. Un domaine déclaré dans la console mais absent du chart
n'est servi par personne (l'ingress ne le connaît pas) ; un domaine du chart que personne n'a déclaré
ouvre la console ordinaire (choix de l'organisation).

**Marque avant la connexion.** Le même lookup rend aussi `brand` (`brand_name`, `primary_color`, `logo_url`),
et la console l'applique avant son premier rendu : couleur, titre de l'onglet, favicon, logo et nom sur la page de
connexion. Le logo se **téléverse** dans « Marque blanche » (PNG ou SVG, 256 Kio) : il est servi par la console
elle-même (`/api/v1/brand/<id>/logo`, route publique sur le même hôte), donc la CSP `img-src 'self'` n'est pas
modifiée. Une `logo_url` https d'un autre hôte reste acceptée mais n'est pas affichée. Pas de configuration de
chart en plus : le VirtualServer du domaine expose déjà `/api`. Le thème de la page Keycloak reste `login_theme`.

## 13. Observabilité (facultatif)

graal **n'exige** ni Prometheus, ni Grafana, ni collecteur : sans eux, il démarre et sert pareil.
Ce qu'il expose, en permanence : `/actuator/prometheus` (graal-api), `/metrics` (moteur low-code,
port `http`), `/metrics` du serveur MCP sur un port à part (`mcp.metrics.port`, s'il est renseigné),
et des traces OpenTelemetry **exportées seulement** si un collecteur est donné
(`api.otel.endpoint`, racine OTLP/HTTP).

### 13.1 Sur un poste (docker compose)

Une seule image, **`grafana/otel-lgtm`** (Grafana, Prometheus, Tempo, Loki, Pyroscope et un
collecteur OpenTelemetry), épinglée dans `dev/compose.yaml` par tag et digest (0.35.0). Comptez
**~0,9 Go à télécharger et 2,7 Go sur disque** ; elle n'est tirée que si on la demande. Empaquetage
sous licence Apache-2.0 ; Grafana, Loki et Tempo qu'elle contient sont sous AGPL-3.0 — sans
incidence pour un usage local, mais c'est un outil de **développement**, jamais une brique livrée.

Activer — deux lignes à décommenter dans `dev/.env` (modèle : `dev/.env.example`) :

```sh
COMPOSE_PROFILES=observability
GRAAL_OTEL_EXPORTER_OTLP_ENDPOINT=http://localhost:4318   # + GRAAL_OTEL_TRACES_SAMPLER_RATIO=1.0
```

ou, ponctuellement, sans rien changer : `docker compose -f dev/compose.yaml --profile observability up -d lgtm`.
Ports publiés sur `127.0.0.1` et surchargeables : Grafana `GRAAL_GRAFANA_PORT` (3000), OTLP
`GRAAL_OTLP_GRPC_PORT` (4317) et `GRAAL_OTLP_HTTP_PORT` (4318). Grafana est en accès anonyme
administrateur (défaut de l'image) : ne publiez pas ces ports ailleurs que sur la boucle locale.

Ce qu'on y voit (`http://localhost:3000`, dossier **graal**) :

| Tableau | Contenu |
|---|---|
| graal — plateforme | API : débit, part de 5xx (hors 501 `feature_disabled`), p95 par route, pool R2DBC, JVM ; coordination (leader, watches, API Kubernetes) ; audit, relevé d'usage ; moteur low-code |
| graal — runs | runs lancés / terminés par statut, durée et attente, échecs par type ; workflows ; notifications ; LLM et agents ; appels d'outils MCP |

Le collecteur scrape graal-api (`host.docker.internal:8080`), le low-code (`:8000`) et le MCP
(`:9464`) lancés sur l'hôte (`GRAAL_OBS_*_TARGET` pour d'autres adresses ; le MCP doit écouter sur
toutes les interfaces : `GRAAL_MCP_HOST=0.0.0.0`). Les traces arrivent dans Tempo (Explore).
Certains panneaux restent vides tant que la métrique correspondante n'est pas émise : c'est attendu.

Les tableaux de bord sont **les fichiers du chart** (`deploy/graal/dashboards/*.json`), montés en
lecture seule : ce qu'on voit sur le poste est ce que le chart livre en cluster.

Sur le k3d de développement : `dev/verrou.sh pile-a 25m -- dev/k3d/observability/up.sh` pose la
même image et les mêmes fichiers dans un namespace `graal-observability` (`--down` pour retirer).

### 13.2 Sur Kubernetes : votre Prometheus et votre Grafana, ou rien

Le chart ne pose **aucun** composant d'observabilité. Il sait seulement se déclarer auprès de ceux
que vous avez déjà — chaque objet derrière un drapeau, tous éteints dans
`values-vanilla.example.yaml` :

| Vous avez | Valeurs de `deploy/graal` | Ce qui est rendu |
|---|---|---|
| Prometheus Operator (kube-prometheus-stack…) | `monitoring.podMonitor.enabled: true` (+ `labels` qu'attend son `podMonitorSelector`) | un `PodMonitor` par composant : API, low-code, MCP |
| … et ses règles | `monitoring.rules.enabled: true`, `monitoring.rules.kind: PrometheusRule` (+ `labels` du `ruleSelector`) | les alertes `graal-*` (`deploy/graal/observability/rules.yaml`), chacune avec son `runbook_url` vers `docs/runbooks/observabilite.md` |
| Opérateur VictoriaMetrics | `{api,lowcode,mcp}.metrics.podScrape.enabled: true` ; `monitoring.rules.kind: VMRule` | des `VMPodScrape` ; les règles en `VMRule` |
| Grafana avec le sidecar de tableaux de bord | `dashboards.enabled: true` (`label`, `labelValue`, `folderAnnotation`, `folder` selon votre sidecar) | un ConfigMap par tableau de bord |
| Un collecteur OpenTelemetry | `api.otel.endpoint: http://<collecteur>:4318` | rien : graal-api exporte ses traces |
| Rien de tout cela | rien | rien — les points de scrape restent servis, personne ne les lit |

Votre politique réseau doit admettre votre collecteur de métriques sur les ports des pods
(graal-api : `http`, ou `management` quand il est séparé ; low-code : 8000 ; MCP : 9464).

