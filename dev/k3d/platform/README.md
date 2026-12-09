# `dev/k3d/platform/` — la plateforme graal, entière, sur le cluster k3d

## Quoi

Monter **les trois charts de `deploy/`, tels quels**, sur le cluster k3d de `dev/k3d/up.sh`, et
prouver que la plateforme répond. C'est le test « graal est remontable sur une infra cible » joué
sur un cluster jetable : mêmes charts, mêmes images, même PSA `restricted`.

```sh
docker compose -f dev/compose.yaml up -d --wait    # SeaweedFS (S3) + Mailpit, vus par les pods
dev/k3d/platform/build-images.sh                   # les 3 images, jamais poussées dans Harbor
dev/k3d/up.sh                                      # cluster, namespaces, RBAC, PSA
dev/k3d/platform/up.sh                             # addons + les 3 charts
dev/smoke/smoke.sh --k3d                           # P1–P7
dev/k3d/down.sh                                    # tout jeter
```

Rien n'est publié sur l'hôte : les contrôles passent par `kubectl port-forward` éphémère.
Aucune commande ne touche autre chose que le contexte `k3d-graal`.

## Ce que ce dossier ajoute, et pourquoi

k3d n'est pas le paved road. Tout ce qui suit existe **déjà** sur les clusters de la plateforme cible ; ici il
faut le poser à la main. Rien de tout cela ne va dans `deploy/` — les garde-fous du chart sont ce
qui le rend acceptable sur l'infra cible.

| Objet | Sur la plateforme | Ici |
|---|---|---|
| Opérateur PostgreSQL Zalando | addon de cluster | `helm`, depuis le chart amont de Zalando (ou l'archive `GRAAL_PG_OPERATOR_CHART`) |
| Kyverno + ClusterPolicy `spilo-restricted` | `platform/kyverno-policies` | `helm` + `manifests/10-…` (copie verbatim) |
| cert-manager + Issuer namespacé `graal-issuer` | addon + la plateforme hôte (dns01 OVH) | `helm` + un Issuer **auto-signé** du même nom |
| Contrôleur NGINX (CRD `VirtualServer`) | `bare-metal` | `helm`, `nginx-stable/nginx-ingress` |
| Secret `graal-app-secrets` | la plateforme hôte ← Infisical `/app` | généré par `up.sh`, mémorisé dans `dev/.env` |
| Pull secret `graal-pull-harbor` | la plateforme hôte ← Infisical `/registry` | inutile : `imagePullSecrets: []` et `k3d image import` |
| Bucket `graal-iceberg` (tables Iceberg du Trino de la plateforme) | RGW, créé hors git (action de Vincent) | `up.sh` le crée dans SeaweedFS (`weed shell`) |
| Clés `TRINO_*` (JWT, secret interne, compte S3) | Infisical `/app` (`backend/ENV.md` §1) | générées dans `dev/.env`, posées dans `graal-app-secrets` |
| Accès de la pile A au Trino du chart | — (graal-api est DANS le cluster) | `manifests/20-trino-nodeport.yaml` : `https://k3d-graal-server-0:30443`, nom porté par le certificat |

Les valeurs générées vont dans **`dev/.env`** (gitignoré, `chmod 600`) : elles sont donc stables
d'un run à l'autre, et `gitleaks dir .` les signale — c'est attendu, voir `dev/CLAUDE.md`.

## Les surcharges de values, ligne à ligne

`values/*-local.yaml` est appliqué **après** `deploy/<chart>/values-dev.yaml` du dépôt de l'exploitant
(`../lacydon-deploy`, ou `GRAAL_EXPLOITANT_DIR` ; `dev/lib/common.sh`). Deux natures s'y
mélangent, et il faut savoir laquelle est laquelle :

**A. de vraies différences d'environnement** — légitimes, elles n'ont rien à faire dans le chart :
images locales au lieu de Harbor, `graal.localhost` au lieu de `dev.graal.systems`, certificat
auto-signé au lieu d'ACME dns01 (mais **https** des deux côtés : `KC_HOSTNAME` fige le schéma, et
en `http://` derrière un ingress qui envoie `X-Forwarded-Proto: https` Keycloak répond **403** sur
toutes ses routes), SeaweedFS de `dev/compose.yaml` au lieu du RGW Ceph, volume de 2 Gi.

**B. des contournements de défauts réels** — ils ne devraient pas exister. Ils sont signalés par
« contournement » dans les fichiers, et listés ci-dessous.

## Défauts trouvés en montant la plateforme

| # | Défaut | Où ça se voit | À qui |
|---|---|---|---|
| 1 | ~~**Le chart et l'application ne parlent pas le même dictionnaire.** Le ConfigMap pose `KEYCLOAK_URL`, `POSTGRES_HOST`, `LOWCODE_URL`, `INTERNAL_ACCESS_TOKEN_URI`… ; `app/src/main/resources/{application,graal-defaults}.yml` lit `GRAAL_KEYCLOAK_URL`, `GRAAL_R2DBC_URL`, `GRAAL_LOWCODE_URL`, `GRAAL_INTERNAL_ACCESS_TOKEN_URI`… Sur 22 clés du ConfigMap, **4** sont lues. Même chose pour le Secret : sur les 7 clés du garde `preflight`, **1** est lue.~~ — **FERMÉ le 2026-09-25.** Le chart s'aligne sur l'application (ADR 0013) et `deploy/check-env-contract.py` refuse le rendu au moindre écart. Re-monté ce jour : `graal/dev` et `graal/prod` « parlent le même dictionnaire ». | l'API démarre, `/actuator/health` est DOWN, et la base visée est `localhost:5432` | backend + deploy, à trancher ensemble |
| 2 | ~~**Une base Zalando refuse toute connexion sans TLS.** Spilo écrit `hostnossl all all all reject` dans `pg_hba.conf`. Sans `sslMode=require`, r2dbc reçoit `PostgresqlAuthenticationFailure: pg_hba.conf rejects connection …, no encryption`. Vrai sur dev et prod aussi.~~ — **FERMÉ.** `sslMode=require` est composé par `graal.r2dbcUrl`, et `wiring.postgresSslMode` est `required` — un vide fait échouer le rendu. Re-mesuré : P1 vert, `r2dbc: UP`. | `/actuator/health` → `r2dbc: DOWN` | backend (URL) ou deploy (ConfigMap) |
| 3 | ~~**Liquibase ne tourne pas, donc il n'y a pas de schéma.** `spring.liquibase.enabled: false`, et `ProtectedLiquibaseConfiguration` est sous `@ConditionalOnProperty("spring.liquibase.ensure.enabled")` que rien ne pose. Aucun `spring.datasource.*` n'existe non plus : même activée, elle n'aurait pas de DataSource JDBC. Base `graal` après démarrage : **0 schéma `s_*`, 0 table applicative**.~~ — **FERMÉ le 2026-09-25.** Liquibase tourne (`graal.systems.app.liquibase`) : 9 changelogs, 8 schémas, 76 tables, seed `graal` à 49 rôles / 18 types d'instance — lus par l'API sur le cluster. | `select … from information_schema.schemata` | backend |
| 4 | ~~**La console ne servait rien** : `/tmp/nginx` n'existait pas, donc `default.conf` n'était jamais rendu, donc aucun `listen 8080`. Corrigé dans `deploy/graal/templates/console.yaml` (montage `subPath`), à corriger durablement dans l'image.~~ — **FERMÉ.** Corrigé dans l'image (`docker/entrypoint.d/05-graal-prepare.sh` crée le répertoire et échoue franchement s'il n'est pas inscriptible) ; la rustine `subPath` a été retirée du chart. Re-mesuré : P5 vert, `/env.js` injecté. | pod en CrashLoop, « connection refused » | corrigé dans deploy ; image → web |
| 5 | ~~**`NGINX_ENTRYPOINT_WORKER_PROCESSES_AUTOTUNE` ne fonctionne pas** : `/etc/nginx/nginx.conf` appartient à `root` et le conteneur tourne en uid 101, donc le script sort en silence. Mesuré : **24 workers nginx pour une limite de 200m**. Le garde-fou 2 de `deploy/CLAUDE.md` le déclare « Fait ».~~ — **FERMÉ.** Le nombre de workers est calculé au démarrage depuis le quota CPU du cgroup et écrit dans `/tmp`. Re-mesuré en `docker run --cpus 0.2` sur un hôte à 24 cœurs : `worker_processes 1`. | `ps` dans le pod console | web (image) |
| 6 | **`deploy/postgres` a une dépendance dure à un moteur de mutation à l'admission.** Sans la ClusterPolicy `spilo-restricted`, le StatefulSet rendu ne crée **aucun** pod dans un namespace PSA `restricted`. Satisfait sur les clusters de la plateforme, nulle part ailleurs — et `deploy/CLAUDE.md` ne le liste pas dans « ce que la plateforme pose ». | `FailedCreate … violates PodSecurity "restricted:latest"` | deploy (documentation) |
| 7 | **Le ServiceAccount `graal-api` est créé deux fois** : par `dev/k3d/manifests/10-serviceaccounts.yaml` (le miroir) et par le chart. Sur l'infra cible, seul le chart le pose. `up.sh` lui donne les marqueurs d'adoption Helm plutôt que de retirer l'objet du miroir — `dev/k3d/up.sh` en a besoin **avant** tout chart pour émettre son kubeconfig. | `exists and cannot be imported into the current release` | dev (assumé), à savoir |
| 8 | **`/actuator/health` tombe en DOWN dès que le SMTP n'est pas configuré** : `spring.mail.properties.mail.smtp.auth: true` est en dur dans `application.yml`, et Jakarta Mail refuse de se connecter sans mot de passe. `graal-defaults.yml` dit pourtant qu'une valeur vide signifie « fonction non configurée ». | `mail: DOWN`, `AuthenticationFailedException` | backend |
| 9 | **Les deux `VirtualServer` dépendent de DEUX réglages du contrôleur NGINX, pas du chart.** (a) `spec.tls.cert-manager` est REFUSÉ si `-enable-cert-manager=false` → `State: Invalid`, l'hôte n'est jamais servi. (b) `server-snippets` est **ignoré en silence** si `-enable-snippets=false` : aucun refus, aucun avertissement dans le statut, et la racine de l'hôte d'identité redirige alors vers la **console d'administration de Keycloak** au lieu de rendre 404. La plateforme cible a bien `enableSnippets: true` — mais rien ne relie ce réglage au chart qui en dépend. | `kubectl get virtualserver`, puis `curl -o /dev/null -w '%{http_code}' https://identity…/` | à savoir (deploy + infra) |
| 10 | **Le chart Kyverno 3.2.6 (celui de la plateforme) ne s'installe plus tel quel** : tous ses hooks et CronJob de ménage tirent `bitnami/kubectl:1.28.5`, image retirée de Docker Hub. `helm --wait` bloque jusqu'au timeout sur le hook post-upgrade. | `ImagePullBackOff` sur `kyverno-clean-reports` | infra (à savoir) |
| 11 | ~~**La garde de l'ADR 0005 ne gardait rien.** Helm efface du YAML rendu toute occurrence littérale de la sentinelle Infisical ; le test arrivait dans le pod sous la forme `[ "$v" = "" ]`, doublon de `[ -z "$v" ]`. Une clé posée à la sentinelle démarrait sans un mot. **Corrigé** dans `deploy/graal/templates/_helpers.tpl` (sentinelle composée à l'exécution), vérifié dans les deux sens.~~ — **FERMÉ.** Sentinelle composée à l'exécution ; vérifiée dans les deux sens le 2026-09-25, y compris en rootfs figé (`docker run --read-only`) : 6 clés présentes → exit 0, une clé vide → exit 1 en la nommant. | `Init:Error` nommant la clé, et rien d'autre | corrigé dans deploy |
| 12 | ~~**`GET /api/v1/tenants/{id}?attribute=realm` répond 401** alors que `GraalSecurityConfig.PUBLIC_MATCHER` la déclare publique. C'est la route dont la page de login de la console a besoin **avant** toute authentification. Mesuré en direct sur le Service, pas seulement derrière l'ingress. **À re-vérifier quand le schéma existera** : sans table `tenant`, le résolveur d'émetteur ne peut de toute façon rien faire — la cause n'est pas isolable aujourd'hui.~~ — **FERMÉ le 2026-09-25, et la cause n'était pas celle-là.** `@EnableWebFluxSecurity` ne porte plus `@Configuration` en Spring Security 7 : la chaîne du projet n'existait pas et Spring Boot servait la sienne. Re-mesuré sur le cluster : lookup public **200**, locataire inconnu **404**, route privée **401 `WWW-Authenticate: Bearer`**. | 401, corps vide | backend (à re-mesurer après le défaut 3) |
| 13 | ~~**Les liens de service Docker polluent l'espace de noms `GRAAL_*`.** Le Service `graal-keycloak-http` injecte `GRAAL_KEYCLOAK_HTTP_PORT=tcp://10.43.77.199:9000`, `GRAAL_KEYCLOAK_HTTP_SERVICE_HOST`, etc. dans TOUS les pods du namespace. Aucune collision aujourd'hui avec ce que l'application lit — mais le préfixe est le même, et `enableServiceLinks: false` n'est posé nulle part.~~ — **FERMÉ.** `enableServiceLinks: false` sur les trois charges. | `env` dans le pod `graal-api` | deploy (à décider) |
| 14 | **Le projet Harbor `graal-runtime` n'existe pas.** Un job de charge tire `registry.example.com/graal-runtime/python:3.11` **anonymement** (règle 4 de `deploy/CLAUDE.md` : `graal-run` n'a pas d'Infisical, donc pas de pull secret). Le registre répond 401 au travers du service de jetons, et la recherche anonyme de projet rend `[]` : ni `graal` ni `graal-runtime` n'y sont. C'est le seul point qui ait fait rougir le smoke du cluster le 2026-09-25 — et ce n'est pas un défaut de la plateforme, c'est un approvisionnement qui manque (PR registre côté infra, puis pousser les images de `runtime-images/`). Prouvé en isolant la cause : la même vérification avec l'image construite localement et importée dans k3d passe — `graal-run-python-ok uid=10001 python=3.11.16 pandas=3.0.6`. | `ErrImagePull`, `401 Unauthorized` sur le HEAD du manifeste | **action de Vincent** (Harbor) |

Le détail — commande, message exact, ce qui est vérifié et ce qui ne l'est pas — est dans le
rapport du chantier `bring-up`.

## Carte

| Chemin | Rôle |
|---|---|
| `build-images.sh` | construit `graal-api`, `graal-lowcode`, `graal-console` en `:bringup`. Ne pousse rien. |
| `up.sh` | addons + Secret local + les trois charts. Idempotent. |
| `values/postgres-local.yaml` | image spilo amont, volume de poste |
| `values/keycloak-local.yaml` | image quay.io, hôte `identity.graal.localhost`, HTTP |
| `values/graal-local.yaml` | images locales, hôte `app.graal.localhost`, **et le contournement du défaut 1** |
| `manifests/10-kyverno-spilo-restricted.yaml` | copie verbatim de la ClusterPolicy de la plateforme |
| `checks/python-job.yaml` | porte J4 : un vrai job Python sur `graal-run`, PSA `restricted` |
| `checks/deux-repliques.sh` | graal-api à deux répliques (D1–D8) |
| `checks/keycloak-deux-repliques.sh` | **Keycloak à deux répliques** (F9.3, 2026-10-10) : pods prêts + PDB, vue Infinispan à 2 membres, éviction acceptée puis refusée par le PDB, sonde continue de jetons et connexions à travers l'ingress pendant le remplacement des deux pods, `refresh_token` d'avant encore valable |
| `checks/openshift-uid-arbitraire.sh` + `checks/scc-restricted-v2.py` | **OpenShift simulé** (F9.5) : namespace PSA `restricted` à part, surcouches `values-openshift.example.yaml`, admission `restricted-v2` jouée par un post-renderer Helm (refuse un UID hors plage, attribue UID et fsGroup), charges `Ready` sous un UID tiré, job python qui écrit, témoin qui échoue |
| `checks/sans-crd-ni-cluster-admin.sh` | **sans CRD ni droit de cluster** (F4.4, F9.2) : rendus vanilla et OpenShift sans objet cluster-scoped ni instance de CRD (comparés à `kubectl api-resources` et aux CRD du cluster), témoin VirtualServer, 20 `auth can-i` refusés au SA graal-api et 4 droits utiles accordés, aucune liaison hors `graal-run` |
| `../../airgap/preuve.sh` | **installation hors ligne** (F9.4) : `deploy/airgap/` joué sur un nœud k3s sans réseau de sortie |

## Preuves du 2026-10-10 (lot L09 : HA, OpenShift, sans CRD, hors ligne)

| Contrôle | Commande | Fenêtre (UTC) | Résultat |
|---|---|---|---|
| Keycloak à 2 répliques | `dev/verrou.sh pile-a 30m -- dev/k3d/platform/checks/keycloak-deux-repliques.sh` | 15:47:41 → 15:51:47 | **11 verts / 0 rouge**. Vue `ISPN000094 … (2)` sur les deux pods (pile `jdbc-ping`) ; éviction de `graal-keycloak-0` → 201, de `-1` en même temps → **429** (PDB) ; **0 échec sur 344** demandes (jeton `client_credentials` de `graal-seed` et connexion `platform-admin`, alternés, à travers l'ingress) de 15:47:50 à 15:49:52 pendant le remplacement des deux pods ; `refresh_token` d'avant → 200 après. Premier passage (15:43:14) : mêmes verts, 0 échec sur 360, deux défauts du SCRIPT corrigés (K6 lu trop tôt, code de sortie de `xargs kill` dans le trap) |
| Keycloak 500m par réplique (dev) | `dev/k3d/platform/up.sh` (values-dev) | 15:40:32 → 15:42:22 | pod `Ready` en **110 s** à 500m (Quarkus démarré en 23 s, startupProbe : 315 s de marge) |
| Sans CRD ni cluster-admin | `dev/verrou.sh pile-a 10m -- dev/k3d/platform/checks/sans-crd-ni-cluster-admin.sh` | 16:29:33 → 16:29:42 | **6 / 0** : vanilla 19 objets (ConfigMap, Deployment, Ingress, Service, ServiceAccount, StatefulSet), 0 cluster-scoped (37 kinds du cluster), 0 CRD (43 kinds de CRD) ; témoin (profil de l'exploitant) : Certificate, Issuer, VirtualServer VUS ; 20/20 refus, 4/4 droits utiles ; seule liaison : `RoleBinding/graal-run/graal-scheduler` |
| Installation hors ligne | `dev/verrou.sh pile-a 60m -- dev/airgap/preuve.sh` | 16:54:48 → 17:02:00 | **14 / 0**. Réseau `graal-airgap-net` `Internal=true`, docker.io / Harbor / 1.1.1.1 injoignables du nœud ; bundle de 10 images (2,7 Gio, 64 s), poussées en 83 s, digests relus (ex. graal-api `sha256:bfe5fbdb…`) ; PostgreSQL, Keycloak, graal-api, console, low-code `Ready`, `/actuator/health` 200 depuis le cluster isolé ; runtimes lowcode, python, toolbox tirés par digest du registre local, pods `Succeeded` ; **10 images de pods, 9 événements `Pulling`, 15 références containerd : toutes sous `graal-airgap-registry:5000/`** (pause et CoreDNS compris, `--system-default-registry`). Cluster supprimé à la fin. Trois passages rouges avant, tous des défauts du SCRIPT de preuve (aide aux identifiants de Docker Desktop par WSL, k3s sans route par défaut sur un réseau interne, `docker exec -i` qui avalait la boucle) |
| OpenShift simulé | `dev/verrou.sh pile-a 40m -- dev/k3d/platform/checks/openshift-uid-arbitraire.sh` | 16:33:08 → 16:35:44 | **9 / 0**, UID tiré **1000700000** : rendu vanilla refusé (12 identités hors plage), rendu OpenShift accepté ; Keycloak, graal-api, console, low-code `Ready` avec `id` = `1000700000:0`, MCP `Ready` (distroless, pas de shell) ; job `graal-runtime-python:openshift-sim` (runtime-images/python reconstruit avec la convention 10001:0 + g=u) `Complete`, écrit `$HOME`, `/workspace`, `/tmp` ; témoin `…/python:3.11` d'avant : `PermissionError: '/home/graal/.cache'` |

## Pièges rencontrés

- **Passer Keycloak de 1 à 2 répliques sur un cluster à UN nœud se bloque** (mesuré le 2026-10-10) :
  `graal-keycloak-1` reste `Pending` — « didn't satisfy existing pods anti-affinity rules » — parce que
  `graal-keycloak-0` porte encore l'anti-affinité REQUISE du sous-chart (le gabarit d'avant), et le
  StatefulSet (`OrderedReady`) ne met pas `-0` à jour tant que `-1` n'est pas prêt. Sortie :
  `kubectl -n graal delete pod graal-keycloak-0` une fois ; il revient avec l'anti-affinité douce.
  Sans objet sur un cluster à plusieurs nœuds (dev, prod).
- **`k3d cluster start` se fige après « Injecting records for hostAliases … into CoreDNS »** (le
  2026-10-10, après trois jours d'arrêt) alors que le nœud est `Ready` et l'entrée `host.k3d.internal`
  écrite : tuer le PID de `k3d` (jamais `pkill -f`) et vérifier `NodeHosts` du ConfigMap `coredns`.

- **`helm --wait` sur un StatefulSet Zalando** : `kubectl rollout status` ne sait lire que
  `RollingUpdate`, et l'opérateur émet du `OnDelete` — « rollout status is only available for
  RollingUpdate strategy type ». Attendre la condition `Ready` du pod.
- **Tuer un `helm upgrade` laisse la release en `pending-upgrade`** et la suivante échoue sur
  « another operation is in progress ». `helm rollback <release> <rev>` la débloque.
- **`pkill -f` attrape le shell de l'agent** (code 144). Utiliser les PID ou `docker stop`.
- **`k3d image import` de spilo + keycloak, c'est ≈ 2 Gio** et plusieurs minutes. `up.sh` saute ce
  qui est déjà dans containerd.
- **Les commentaires `` `# …` `` en ligne dans une commande shell sont EXÉCUTÉS** dès qu'ils
  contiennent eux-mêmes une apostrophe inverse. Commenter au-dessus, jamais dedans.
