# lowcode/ — notes d'import (J1)

Importé depuis l'ancien monorepo (`platform/application/low-code`)
(chemin corrigé le 2026-09-24 : ce poste monte le legacy à
l'ancien monorepo) **as-is**, aucun
refactor. Seuls changements : secrets scrubbés (voir plus bas) et suppression des
caches (aucun `__pycache__`/`.venv`/`.git` présent dans le legacy — rien à exclure sur
ce point). 216 fichiers, 2,2 Mo. `gitleaks dir lowcode --redact --no-banner` → **0**
(vérifié aussi avec le `.gitleaks.toml` du repo, plus strict : 0 également).

## Secrets scrubbés

| Fichier | Avant | Après |
|---|---|---|
| `prod.env`, `test.env` | Ne portaient que des chemins (`CODE_FOLDER_PATH`, `RESULT_FOLDER_PATH`), pas de secret réel. Mais `docker-compose{,.test}.yaml` chargent déjà un `.env` générique (gitignoré) — deux fichiers d'env partiels et non branchés étaient trompeurs. | Supprimés. Remplacés par `.env.example` consolidé (toutes les variables lues par l'app, trouvées par grep sur `config(...)`/`os.getenv`). |
| `src/etl/liquibase.properties` | `url: jdbc:postgresql://db:5432/admin`, `username: admin`, `password: admin` en clair | `url: ${LOWCODE_DB_URL}`, `username: ${LOWCODE_DB_USER}`, `password: ${LOWCODE_DB_PASSWORD}` |
| `query.bash` (exemple curl du endpoint `/code`) | Clés S3 factices en clair (`access_key`/`secret_key`/`session_token`) dans un payload d'exemple | Remplacées par `EXAMPLE_ACCESS_KEY` / `EXAMPLE_SECRET_KEY` / `EXAMPLE_SESSION_TOKEN` |
| `tests/e2e/resources/dags/{sql_con,sql_connector_no_write}.json` + `tests/e2e/components/postgre_spec.py` | `password: "postgresql_docker_test"` (mot de passe d'un conteneur Postgres **éphémère** de test, pas un vrai secret, mais déclenche la règle gitleaks du repo car il ressemble à un mot de passe réel) | `"changeme-docker-test"` (remplacé des deux côtés pour rester cohérent : le composant e2e lance le conteneur avec ce mot de passe, les fixtures JSON s'y connectent) |
| `tests/e2e/resources/dags/azure_con.json` + `tests/unit/dag/test_service.py` | `"sas_token": "sas_token"` | `"changeme-sas-token"` (remplacé des deux côtés) |

Rien d'autre trouvé : pas de `.pem/.key/.p12/.jks`, pas de kubeconfig, pas de tfstate.
Les occurrences de `password`/`secret`/`access_key` dans `src/etl/dag/visitors/**` sont
des templates de génération de code (f-strings qui interpolent les champs d'un
connecteur **fourni par l'utilisateur** dans le Pandas/PySpark/Java/Flink/Beam généré)
— ce sont des noms de champs, pas des secrets littéraux, rien à scrubber.


---

# Modernisation J2 (2026-09-24)

Branche `lowcode/modernisation`. Trois chantiers : remonter les versions, couper
les dépendances listées au J1, durcir l'image. Plus **l'instruction** de la
question des conventions d'appel, qui ne peut pas être tranchée ici seule.

## 1. Versions — avant / après

Toutes relevées sur PyPI le 2026-09-24 avant d'être posées.

| Composant | Avant (figé 2023) | Après |
|---|---|---|
| Python | `^3.9` (image `3.11-slim-bullseye`) | `>=3.13` — `.python-version` : `3.13` |
| Gestionnaire | poetry 1.4.2 + `requirements.txt` exporté | **uv 0.11.27**, `uv.lock` |
| Emballage | `[tool.poetry]`, `packages=[{include="src"}]` | PEP 621 + hatchling, paquet `etl` installé |
| fastapi | 0.95.1 | **0.141.1** |
| pydantic | **1.10.7** | **2.13.5** |
| uvicorn | 0.22.0 | 0.53.0 |
| hypercorn | 0.14.4 (2ᵉ serveur ASGI) | *supprimé* |
| starlette (transitif) | 0.26.1 | 1.7.0 |
| starlette-exporter | 0.15.1 | 0.24.0 |
| pandas | 2.0.1 | 2.3.3 (borné `<3`, voir ci-dessous) |
| pyarrow | 12.0.0 | 25.0.1 |
| sqlalchemy | 2.0.19 | 2.0.54 |
| networkx | 3.1 | 3.7 |
| multipledispatch | 0.6.0 | 1.0.0 |
| psycopg2-binary | 2.9.7 | 2.9.13 |
| adlfs | 2023.4.0 | 2026.8.0 |
| pytest / pytest-cov | 7.3 / 4.1 | 9.1.1 / 7.1.0 |
| pyliquibase | 2.0.13 | *supprimé* |
| SDK `graalsystems` | git | *supprimé* |
| oauthlib / requests-oauthlib | 3.2.2 / 1.3.1 | *supprimés* |
| boto3, docker, azure-mgmt-*, python-dotenv | dépendances de runtime | déplacées dans le groupe `e2e` |
| fastparquet | 2023.4.0 | *supprimée* (aucun import) |
| ruff | — | 0.16.8, configuré et vert |

**Pourquoi pas Python 3.14** (disponible sur le poste et sur PyPI) : 3.13 est ce
que demandait la consigne, c'est la version de l'image `python:3.13-slim`
épinglée, et elle est déjà installée localement — donc aucune dépendance au
réseau sortant, qui est lent sur ce poste. Monter en 3.14 se fera en changeant
deux lignes (`.python-version`, digest de la base) et en rejouant les tests.

**Pourquoi pandas est borné à `<3`** : pandas 3 bascule le dtype par défaut des
colonnes texte (PDEP-14). Les types rendus par `POST /tasks/{task_id}/metadata`
— donc ce que l'éditeur de la console affiche — en dépendent directement. C'est
une migration à part, à faire avec les schémas de référence des tests e2e.

### Le piège de pydantic 2 à connaître

En pydantic 1, `champ: Optional[X] = Field(description=…)` **sans `default`**
valait implicitement `None`. En pydantic 2 le champ devient **obligatoire**.
**12 champs** étaient dans ce cas : `S3ConnectorOptions.session_token` /
`.endpoint` / `.region_name`, `DBConnector.options`, `SQLConnector.options`,
`ParquetWriter.partition_by` / `.mode` / `.compression`, `PrintParams.number_of_lines`,
`PrintTask.params`, `ValidityAction.language`, `NotNullFilter.right`. Sans
`default=None` explicite, des DAG parfaitement valides seraient tombés en 422 —
et rien n'aurait échoué au démarrage pour le signaler.

> Le message du commit `fbc9bd1` annonce 11 champs : c'est une erreur de compte,
> il y en a bien 12 (la liste qu'il donne en contient 12).

Le reste de la migration : `__root__` → `RootModel` (`.root`), `@validator` →
`@field_validator` + `@classmethod`, `.dict()` → `.model_dump()`,
`update_forward_refs()` → `model_rebuild()`, `conlist(min_items=…)` →
`min_length=`, `PrivateAttr()` + `Config.underscore_attrs_are_private`
supprimés. **Le JSON sur le fil est inchangé.**

## 2. Les dépendances à couper — sort de chacune

| # (J1) | Dépendance | Sort |
|---|---|---|
| 1 | SDK `github.com/graalsystems/sdk` | **Supprimé.** Son seul appelant était `src/etl/session/*`. Part avec lui. |
| 2 | Synchro catalogue GitHub (`marketplace/**`, `OWNER=graalsystems`, SHA d'arbre figé, `/github/webhook`, `/github/sync`) | **Supprimée**, avec tout le module `marketplace`. C'était la seule route du service à exiger un secret (`GITHUB_TOKEN`). La galerie de templates est « masquée » au périmètre v1 ; quand elle reviendra, sa place est dans graal-api. Voir [ADR 0009](../docs/adr/0009-lowcode-service-sans-etat.md). |
| 3 | Sessions Zeppelin (`session/**`, table `sessions`, conteneur `apache/zeppelin:0.10.0`) | **Supprimées.** « Preview live » = supprimer au périmètre v1. `docker-compose.test.yaml` disparaît aussi. |
| 4 | JDK 11 embarqué (`apt-get install -y openjdk-11-jdk`) | **Supprimé.** Il n'était là que pour `pyliquibase`. `command -v java` dans l'image ne rend plus rien. |
| 5 | Dockerfile sans `USER` (tourne root) | **Corrigé** : `USER 10001`, rootfs en lecture seule, bases par digest. Détail au §3. |
| 6 | Schéma `s_lowcode` + Liquibase (`db/changelog/**`, `liquibase.properties`, `init.sql`, `postgres.Dockerfile`) | **Supprimés.** Ils n'existaient que pour les points 2 et 3. Le service est désormais **sans état**. |
| 7 | FastAPI 0.95 / pydantic 1.10 | **Migrés** (§1). |
| 8 | Dépendances Azure | **Conservées, mais dégraissées.** `adlfs` reste une dépendance de runtime (connecteur Azure, `connectors.py:468`). `azure-mgmt-resource`, `azure-mgmt-storage`, `azure-storage-blob` et `python-dotenv` n'étaient importés **que** par `tests/e2e/components/azure_blob_spec.py` : déplacés dans le groupe `e2e`. Ne restent dans l'image que celles qu'`adlfs` tire réellement. |

**Trouvé en plus, et traité :**

| # | Trouvaille | Sort |
|---|---|---|
| 9 | `logging.conf` écrivait `low_code.log` **dans le répertoire courant** | **Corrigé** : stdout uniquement. C'était le défaut qui aurait fait planter le pod au démarrage avec un rootfs en lecture seule — et il invalidait le pari « rien n'écrit hors de /tmp » du chart. |
| 10 | `run.py` ignorait la variable `PORT` que la ConfigMap du chart injecte, et lançait **8 workers** uvicorn pour 500m de CPU | **Corrigé** : `HOST`/`PORT`/`WORKERS` lus dans l'environnement, 1 worker par défaut. |
| 11 | `boto3`, `docker`, `fastparquet`, `jinja2`, `httpx`, `requests`, `pyyaml` déclarés en runtime, **aucun import** dans `src/` | **Retirés** du runtime (dev/e2e ou supprimés). |
| 12 | Les tests importaient `src.etl.*` pendant que l'app importait `etl.*` : **deux arbres de modules**, donc deux jeux de modèles pydantic, et un `patch("src.etl…")` qui ne touchait pas l'app servie | **Corrigé** : tout passe par le paquet installé `etl`. `src/__init__.py` supprimé. |
| 13 | `HTTPException(detail=<objet exception>)` | **Corrigé** en `str(exception)` : un objet d'exception n'est pas sérialisable, la réponse échouait à l'encodage et rendait un 500 opaque au lieu du 400 attendu. |
| 14 | `FlinkIOVisitor.visit(ParquetReader)` faisait `structure.items()` sur une **liste** | **Corrigé** (commit dédié). Tout export Flink d'une lecture parquet avec schéma rendait un 400. Défaut du legacy, pas une régression. |
| 15 | Les générateurs produisaient `include = '\.pyi?$'` depuis une f-string non brute | **Corrigé** (`rf"""`). SyntaxWarning en 3.12+, **erreur** en 3.15. |
| 16 | 4 tests de `test_router.py` passaient un `APIRouter` nu à `TestClient` | **Corrigés** : ils montent une vraie application. Ça ne marchait que par accident sur FastAPI 0.95. |

**Ce qui est explicitement GARDÉ** : tous les visiteurs DAG → code, les six
langages, l'export de code, `POST /tasks/{task_id}/metadata`, et
`Dag.get_notebook_code()` — qui rend le code ligne à ligne plutôt qu'en archive.
Son ancien appelant était Zeppelin, mais c'est la forme dont l'éditeur de la
console aura besoin : couper un visiteur DAG → code parce qu'il servait à la
preview aurait été une erreur.

## 3. L'image

`registry.example.com/graal/graal-lowcode:<tag>`. **Non poussée** : tag
local `:dev` uniquement.

| | Avant | Après |
|---|---|---|
| Base | `python:3.11-slim-bullseye` (tag flottant) | `python:3.13-slim` **par digest** `sha256:8d9d0b8b…` |
| Construction | mono-étage, poetry installé dans l'image | multi-étage, `uv sync --locked --no-dev --no-editable`, seul `/opt/venv` est copié |
| Utilisateur | **root** (aucune directive `USER`) | `USER 10001` (uid numérique + entrée `/etc/passwd`) |
| Rootfs | inscriptible (et le service y écrivait un log) | **lecture seule**, `HOME=/tmp`, `TMPDIR=/tmp`, `WORKDIR /tmp` |
| JDK | `openjdk-11-jdk` | aucun |
| Contexte de build | tout le dossier (dont `.venv/` et les données e2e) | `.dockerignore` en liste blanche |
| Sonde | aucune | `HEALTHCHECK` sur `/health/readiness` |

**Mesuré** (poste de développement, 2026-09-24) : build **56 s**, image **557 MB** (7 couches,
dont **439 MB** pour `/opt/venv` — pyarrow et les dépendances azure d'`adlfs` en
font l'essentiel). La taille de l'image legacy **n'a pas été mesurée** : elle
n'a pas été reconstruite.

**Smoke** (`--read-only --tmpfs /tmp --user 10001:0 --cap-drop ALL
--security-opt no-new-privileges`) : conteneur `healthy` en 7 s ;
`/health/liveness`, `/health/readiness`, `GET /tasks/actions` → `["code","verify"]`,
`/metrics`, `/openapi.json` répondent ; `POST /tasks/actions`
`{"type":"code","language":"pyspark"}` sur `local_con.json` → **200
`application/zip`, 1030 octets**, archive valide, `src/code.py` PySpark correct ;
`touch /opt/venv/x` → « Read-only file system ».

**Pour le propriétaire de `deploy/`** : les sondes du chart tapent `/docs` avec
un commentaire « NON VÉRIFIÉ ». `/health/liveness` et `/health/readiness`
existent, sont exclues des métriques, et ne dépendent pas de la doc générée —
les préférer. Le forçage `runAsUser: 10001` du chart peut être retiré ; il reste
inoffensif puisque l'image porte le même uid.

## 4. HTTP API — ce que le service expose aujourd'hui

Relevé sur `/openapi.json` de l'image qui tourne, pas sur le code.

| Méthode | Route | Notes |
|---|---|---|
| POST | `/tasks/actions` | **La route qui compte.** Corps `{"type": "verify"\|"code", "language": <LanguageType>, "dag": {…}}`. `verify` rend `[schéma, frameworks]` en JSON ; `code` rend une archive `application/zip`. |
| GET | `/tasks/actions` | `["code","verify"]` |
| POST | `/tasks/{task_id}/metadata` | Inférence de schéma : **lit un échantillon de la source de l'utilisateur** |
| POST | `/code?language=<LanguageType>` | **DEPRECATED depuis 2023-10-31.** Plus aucun appelant dans ce dépôt (voir §5). |
| GET | `/`, `/health`, `/health/liveness`, `/health/readiness` | — |
| GET | `/metrics` | Prometheus, préfixe `low_code` |

`LanguageType` : `pyspark`, `pandas`, `java`, `dask`, `beam`, `flink`.

Routes **disparues** : `/templates/**`, `/renders/**`, `/github/**`,
`/sessions/**`, `/workspace/**`.

## 5. Les 3 conventions d'appel — instruction et recommandation

> Cette section remplace la note du J1. Elle s'appuie sur une relecture du
> legacy l'ancien monorepo (HEAD `f8e77e7e9`, 2026-02-10) et de son
> historique. **Elle ne décide rien côté `backend/`** : elle donne les preuves,
> la recommandation, et ce qu'il faut changer de chaque côté.

### 5.1 Ce que le J1 a pris pour une divergence était une chaîne

Il n'y a pas trois appelants du même service. Il y a **un microservice Java
intermédiaire que le J1 n'avait pas vu** — `platform/application/api/code/`
(« code-api », Spring WebFlux, port 8088) — et **un quatrième appelant**, le
front. Ni (1) ni (2) ne parlent au FastAPI.

```
JobManager.java:340
  └─> RemoteCodeVerifierAdapterImpl ──POST {urls.code.url}/code?verify──┐
                                                                        ├─> code-api (Java, 8088)
init-container low-code.yaml.ftl:32 ──POST {api-endpoint}/api/v1/code?download──> gateway ──┘
                                                                        │
                                                         CodeManager ─> EtlInterpreter
                                                                        │
                        ┌───────────────────────────────────────────────┴──────────────┐
                        ▼                                                              ▼
        POST {etl.url}/tasks/actions  (validation)              POST {etl.url}/code?language=  (génération)
                        └──────────────────> FastAPI low-code (8000) <──────────────────┘

+ chemin parallèle : UI Angular ─> gateway (/api/v1/tasks/**, StripPrefix=2) ─> FastAPI EN DIRECT
```

Les preuves, avec chemins et lignes dans l'ancien monorepo :

| Fait | Preuve |
|---|---|
| `urls.code.url` **contient déjà `/api/v1`** et pointe sur le code-api Java, pas sur le Python | `platform/iac/helm/templates/shared-api-configmap.yml:35-36` : `url: http://platform-code-api-svc.<ns>.svc.cluster.local:80/api/v1` ; profil local `api/system/server/src/main/resources/shared-api.yml:23-24` |
| `?verify` et `?download` sont les **discriminants de route du code-api Java**, pas du Python | `api/code/extensions/rest-api/…/RestApiConfig.java:75-91` : `.POST("", r -> r.queryParams().containsKey("verify") && …, codeHandler::verifyCode)` |
| Le code-api porte lui-même le préfixe `/api/v1` | `api/code/extensions/rest-api/…/Constants.java:17-18` + `RestApiConfig.java:76` |
| La gateway **ne réécrit pas** `/api/v1/code/**` | `platform/iac/helm/templates/gateway-api-configmap.yml:239-243` : route `code-service`, aucun filtre |
| La gateway **strippe** `/api/v1` pour `tasks`, `templates`, `renders`, `sessions`, `github` | `gateway-api-configmap.yml:217-238`, `StripPrefix=2` |
| Le code-api appelle le FastAPI **à la racine**, sans préfixe | `api/code/extensions/etl-interpreter/…/EtlInterpreter.java:45-47` + `iac/helm/templates/code-api-configmap.yml:30-31` : `etl.url = http://platform-low-code-svc.<ns>:8000` |
| Le FastAPI n'a **aucun `root_path`** | `grep -rn "root_path" platform/application/low-code/` → 0 résultat ; `run.py:18-25` ; `main.py:67-75` ; aucun `prefix=` sur les `include_router` |
| `?verify` / `?download` **n'ont jamais existé** côté Python | `git log -S "?verify" -- platform/application/low-code` → **0 commit**. Idem `?download`. |
| Le header est **`X-Tenant`**, pas `X-Tenant-Id` | `api/shared/rest-api-core/…/TenantUtils.java:18` : `X_TENANT_ID = "X-Tenant"` (la constante Java porte un autre nom que sa valeur — c'est ce qui a trompé le J1) |
| Le front `low-code-ui` **ne fait aucun appel HTTP** | `grep -rn "fetch(\|axios" platform/application/low-code-ui/src` → 0. C'est une iframe qui parle en `postMessage` à l'UI Angular, qui appelle pour elle. |
| L'UI Angular utilise **les deux chemins**, selon l'action | `ui/src/app/draw/draw.component.ts:612-632` (`verify_code` → `tasksService.applyTask`) et `:123-137` (`export_code` → `applyTask` type `code`) vs `:379-388` (`add_code_to_workspace` → `codeService.downloadCode`) |

### 5.2 La datation : qui est en retard sur qui

| Date | Commit | Événement |
|---|---|---|
| 2023-05-31 | `cb5b24394` | L'init-container gagne `POST …/api/v1/code?download&source=etl&destination=${mode}` |
| 2023-06-20 | `11fc8325b` | `RemoteCodeVerifierAdapterImpl` gagne `/code?verify&…` et **le client Feign généré `CodeApiClient` est supprimé** au profit d'un `WebClient` écrit à la main — le vestige commenté (`:140-156`) date de là |
| **2023-10-31** | **`da0361a66`** | **Rupture côté Python** : `/dags/actions` disparaît, `POST /tasks/actions` apparaît, et `# ----- DEPRECATED -----` est posé au-dessus de `POST /code` |
| 2023-11-07 | `1eb39428f` | Le Java rattrape pour la **validation** : `/dags/actions` → `/tasks/actions`. Commit intitulé « quick fix », 7 jours de retard, sans ticket |
| — | — | **Le Java n'a JAMAIS rattrapé pour la génération** : `EtlInterpreter.java:63-66` appelle encore `/code?language=` à HEAD (2026-02-10). **2 ans et 3 mois.** |
| 2025-03-27 | `62f07234f` | Dernière retouche de `low-code.yaml.ftl` : ajout d'un `--user-agent`. L'URL est inchangée depuis 2023 |

**Pourquoi `/code` a survécu** : aucun test Python ne couvrait `/tasks/actions`,
pendant que le helper e2e (`dag.py:300`) tapait la route dépréciée. Le seul
filet de sécurité gardait en vie précisément ce qu'il fallait retirer.
**Corrigé sur cette branche** : `tests/unit/dag/test_code_export.py` couvre
`/tasks/actions` (verify + code, six langages) et le helper e2e a été porté.
`grep -rn '/code?' src tests` ne rend plus qu'un commentaire.

### 5.3 Recommandation

**La route qui gagne : `POST /tasks/actions`, à la racine du FastAPI.**

Raisons : c'est la seule non dépréciée ; elle porte les **deux** actions
(`verify` et `code`) ; c'est déjà ce que la console utilisait ; et `?verify` /
`?download` appartiennent à un service — le code-api Java — que graal **ne
garde pas** (13 microservices → 1 monolithe). Ces deux formes n'ont donc pas à
être portées : elles n'ont jamais décrit un contrat du moteur low-code.

**Ce que `graal-api` doit appeler** :

```
POST  ${LOWCODE_URL}/tasks/actions
Content-Type: application/json
Accept: application/zip          (pour type=code ; sinon application/json)

{"type": "verify" | "code",
 "language": "pyspark" | "pandas" | "java" | "dask" | "beam" | "flink",
 "dag": { … }}
```

- `LOWCODE_URL` existe déjà dans `deploy/graal/templates/api-configmap.yaml:66`
  et vaut `http://<release>-lowcode-svc` — **sans chemin**. C'est la bonne
  valeur : ne rien y ajouter.
- **Aucun en-tête d'authentification, aucun `X-Tenant`.** Le service est
  ClusterIP, sans route publique, et le chart ne lui monte aucun secret : il n'a
  rien pour vérifier un jeton. Le contrôle du tenant et des droits appartient à
  `graal-api`, en amont. Lui envoyer `X-Tenant` ne ferait qu'entretenir
  l'illusion d'un contrôle côté low-code.
- **Préfixe** : le low-code n'a pas de `root_path` et répond sur `/`. C'est donc
  à `graal-api` de retirer son propre préfixe avant d'appeler — exactement ce
  que faisait le `StripPrefix=2` de la gateway. Si le backend préfère
  transmettre le préfixe, le service sait l'absorber : poser
  `LOWCODE_ROOT_PATH=/api/v1` dans la ConfigMap (`values.yaml`,
  `lowcode.config`). **Par défaut, vide.**

**Ce qu'il faut changer de chaque côté** :

| Côté | Changement | État |
|---|---|---|
| `lowcode/` | `/tasks/actions` couvert par des tests ; dernier appelant interne de `/code?language=` porté ; bouton `LOWCODE_ROOT_PATH` ajouté | **fait** |
| `lowcode/` | Supprimer `POST /code` (routeur `dag/router.py:98-157`) | **à faire, une fois que `graal-api` ne l'appelle plus.** Volontairement pas fait ici : le contrat a un deuxième bout, hors de ce worktree |
| `backend/` | `RemoteCodeVerifierAdapterImpl` : `POST {code-api}/code?verify&source&destination` multipart → `POST {LOWCODE_URL}/tasks/actions` JSON `{"type":"verify", "language": destination, "dag": …}`. Le paramètre `source` disparaît : il ne servait qu'à choisir un interpréteur (`EtlInterpreter.isSupported` = `"etl".equalsIgnoreCase(source)`), et il n'y en avait qu'un | à faire |
| `backend/` | Le rôle du code-api (validation + génération) revient à `graal-api`. `EtlInterpreter.translate()` doit passer de `/code?language=` à `/tasks/actions` avec `type=code` | à faire |
| `backend/` | **`mode` ≠ `LanguageType`** : le template `low-code.yaml.ftl` accepte `pyspark\|pandas\|flink\|ray\|apache_beam\|dask`. Le low-code ne connaît ni `ray`, ni `apache_beam` (c'est `beam`). Un job `ray` ou `apache_beam` part aujourd'hui en 422. **Il faut une table de correspondance explicite, ou aligner les deux listes** | à trancher |
| `backend/` | L'init-container `low-code.yaml.ftl` va chercher son code **lui-même**, sur l'API publique, avec un jeton client-credentials et un `curl -k`. Proposition : `graal-api` génère l'archive à la création du job et la fournit au pod. Ça supprime le jeton, l'appel sortant et le `-k` | à trancher |
| `backend/` | Header : `X-Tenant` (la constante Java s'appelle `X_TENANT_ID`, sa valeur est `X-Tenant`) | à corriger dans toute note qui dit `X-Tenant-Id` |
| `backend/protocol` | Si `merged.yaml` garde `downloadCode` / `applyTask` (opérations de `code-v100.yaml`), les chemins publics **ne changent pas** : seule l'implémentation change de service. C'est ce qui permet de faire cette bascule sans toucher au client généré du front | à vérifier au S4 |

**Ce qui n'est pas vérifié** : rien de tout ceci n'a été confronté à une instance
déployée. `graal-api` ne démarre pas encore, et le legacy n'est plus en ligne
(son déploiement a été retiré le 2026-09-01). La recommandation s'appuie sur
la lecture du code et de l'historique, plus le comportement **mesuré** du
FastAPI modernisé qui tourne ici.

## 6. Lancer en local

```bash
cd lowcode
uv sync                      # crée .venv (Python 3.13)
uv run python -m etl.run     # http://127.0.0.1:8000 — doc sur /docs
uv run pytest tests/unit -q  # 51 tests
uv run ruff check src tests
./query.bash                 # un DAG -> etl_code_archive.zip
```

Ou en conteneur : `docker compose up --build` (un seul service, plus de Postgres
ni de Zeppelin).

Les tests **e2e** (`tests/e2e/`) exécutent le code généré dans de vrais
conteneurs (MinIO, Postgres, Azurite, runtimes Spark/Flink/Beam). Ils demandent
un démon Docker et `uv sync --group e2e`. **Ils n'ont pas été rejoués** lors de
cette modernisation.

## 7. Ce qui n'est PAS vérifié

- **Les tests e2e n'ont pas tourné** (ni avant, ni après) : ils tirent des images
  Spark/Flink/Beam et un compte Azure. Les visiteurs sont donc couverts par la
  génération (l'archive est produite et son contenu contrôlé pour Pandas), pas
  par l'**exécution** du code généré.
- **Aucun déploiement Kubernetes** : l'image n'a pas été soumise à un vrai
  contrôleur d'admission PSA, seulement aux contraintes équivalentes en Docker
  (`--read-only`, `--user`, `--cap-drop ALL`, `no-new-privileges`).
- **L'image n'est pas poussée** dans Harbor.
- **La taille de l'image legacy n'a pas été mesurée** : elle n'a pas été
  reconstruite (JDK + poetry + réseau lent).
- **`POST /tasks/{task_id}/metadata` n'a pas été éprouvée contre une vraie source
  SQL ou Azure** : seulement sur fichier local (tests unitaires) et sur le DAG
  d'exemple. Le chemin `sqlalchemy` (`params.py:331-347`) n'est pas couvert.
- **pandas 3 n'a pas été essayé** ; le bornage `<3` est une précaution motivée,
  pas un constat d'échec.
- **Rien n'a été confronté au backend** : la recommandation du §5 est une
  instruction, pas une intégration.
