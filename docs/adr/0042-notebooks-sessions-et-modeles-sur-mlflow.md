# ADR 0042 — Le registre de modèles et les expériences de graal sont ceux de MLflow ; un notebook est un run, une session un espace de travail

**Date** : 2026-10-10 · **Statut** : proposée (lot L02 du programme « graal complet », décision technique tranchée
par le lot, à valider par Vincent à la revue) · **Portée** : `backend/app` (`system.mlflow`, `ModelManager`,
`ModelHandler`), `backend/protocol` (schémas `Model`, `ModelVersion`), `web/apps/console` et `web/apps/mcp`
(écrans et outils du registre) · **Lot** : L02 « Notebooks, sessions et modèles »

> Cette fiche est écrite par étapes, une par PR du lot, dans l'ordre de merge : §1 registre de modèles,
> §2 expériences, §3 MLflow par défaut, §4 job notebook, §5 sessions interactives, §6 outils MCP.

## Contexte

Deux registres coexistaient sans se voir :

- **le registre « maison » `/api/v1/models`** (tag `model` du contrat, 11 opérations) : coupé en 501 le
  2026-10-02 (dette 56 de `backend/CLAUDE.md`). Il n'avait jamais fonctionné (SQL sans schéma, table de
  versions sans `model_id`), ne vérifiait aucun droit, et trois de ses opérations (`updateModel`,
  `createModelVersion`, `updateModelVersion`) n'avaient même pas de routeur ;
- **le registre de MLflow** derrière le proxy `/mlflow/<locataire>/<projet>/**` (décision D3, ouvert le
  2026-10-03) : noms préfixés `<locataire>.<projet>.`, tags d'appartenance `graal.tenant` / `graal.project`
  imposés, version créée seulement depuis une source du projet, droits `/experiment/*` du projet. Prouvé
  par le vrai client `mlflow` 3.16.1 (`register_model`, `load_model("models:/…")`).

La console a pourtant ses écrans de registre écrits contre `/api/v1/models` (`features/ml/models`), et le
serving (F7.4, lot L03) a besoin d'un registre lisible par l'API pour savoir quoi servir.

## Options (registre)

| | Option | Une seule vérité | Coût |
|---|---|---|---|
| A | Rouvrir le registre maison (tables `s_system.model`, `modelversion`, stockage S3 propre, rôles `/model/*`) | **Non** : un modèle enregistré par `mlflow.register_model` n'apparaît pas dans `/api/v1/models`, et inversement — deux registres à synchroniser | L, plus la synchronisation |
| B | `/api/v1/models` en **façade du registre de MLflow**, avec les conventions du proxy | **Oui** : le client `mlflow` et l'API voient les mêmes modèles | M |
| C | Retirer `/api/v1/models` du produit | — | Interdit : le contrat ne perd jamais d'opération (règle 1), et la console comme le serving en ont besoin |

## Décision

### §1 — Le registre de modèles `/api/v1/models` est celui de MLflow (option B)

1. **Un seul registre.** `ModelManager` (domaine) passe par le port `ModelRegistryAdapter`, implémenté par
   `system.mlflow.MlflowModelRegistryAdapter` sur le serveur MLflow interne (`graal.mlflow.url`, le même que
   le proxy). Un modèle graal **est** le modèle enregistré MLflow `<locataire>.<projet>.<nom>`, porteur des
   tags `graal.tenant` et `graal.project` ; une version **est** la version MLflow, numérotée par MLflow. Ce
   que le client `mlflow` enregistre par le proxy se lit dans `/api/v1/models`, et inversement
   (`ModelRegistryContextTest#theProxyAndTheApiShareOneRegistry`). Les conventions de nommage sont recopiées
   (deux adaptateurs ne dépendent pas l'un de l'autre) et comparées par `MlflowNamesAgreementTest`.
2. **Identifiant** : `<projet>.<nom>` (un identifiant de projet ne porte pas de point ; MLflow refuse `/` et
   `:` dans un nom). Il suit le nom : un renommage change l'identifiant (réponse du `PATCH`). Le nom MLflow
   complet s'en déduit : `<locataire>.<identifiant>`, c'est-à-dire `models:/<locataire>.<projet>.<nom>/<version>`.
3. **Contrat (additions, `NON_EMPTY`)** : `Model.project_id` (obligatoire à la création, immuable) ;
   `ModelVersion.model_id`, `project_id`, `source`, `run_id`, `experiment_id`, `stage`
   (`None`/`Staging`/`Production`/`Archived`), `status`, `aliases`. La convention de la console
   (`metadata.stage`, `metadata.run_id`, `metadata.experiment_id`, `metadata.project_id`, `metadata.source`)
   est **aussi** remplie à la lecture et lue à l'écriture : les écrans existants marchent sans changement de
   modèle de données.
4. **Droits : ceux des expériences du projet**, comme le proxy (choix déjà écrit au 2026-10-03 : « un modèle
   enregistré prolonge les runs d'un projet ; pas de rôles à part ») — lire `/experiment/read`, créer et
   modifier `/experiment/edit`, supprimer `/experiment/delete`, toujours sur le **projet** propriétaire. Un
   modèle qu'on ne peut pas lire est **absent** (404, et la liste le filtre) : pas d'oracle. Le droit
   d'écriture est vérifié AVANT toute validation du corps (`RightBeforeValidationTest`).
5. **Une version ne naît que d'une source du projet** : `runs:/<run>/<chemin>`, `mlflow-artifacts:/<expérience>/…`
   ou `models:/<modèle journalisé>`, dont l'expérience porte les tags du projet (même règle que
   `MlflowProxyHandler#ensureSource`). Une URI `s3://` arbitraire est refusée (400 `MODEL_INVALID`) : sinon le
   registre servirait à publier, sous le nom du projet, les poids d'un autre. Source et run sont immuables.
6. **Artefacts** : `GET /models/{id}/versions/{v}` (`downloadModel`) rend les artefacts SERVIS de la version
   en **archive zip produite en flux** (listés par l'API `mlflow-artifacts`, bornés : 10 000 fichiers et
   8 Gio par défaut, `graal.mlflow.models.max-artifact-files|bytes`) ; `…/metadata` rend le nom de l'archive,
   la taille cumulée des fichiers et `application/zip`. C'est ce que consomme le serving (L03) par le port
   `ModelManagerInputPort` (`findModelVersion`, `downloadModel`).
7. **Pannes** : aucun serveur configuré → **501 `feature_disabled: mlflow`** (règle 2), comme le proxy ;
   serveur injoignable ou en 5xx → **503 `SERVICE_UNAVAILABLE`** (`ServiceUnavailableException`, nouvelle
   branche de `RefusalStatus`), jamais 500. MLflow est **activé par défaut** dans le chart (§3) : le chemin
   par défaut du produit sert le registre.
8. **Le registre maison disparaît du chemin** : `R2dbcModelMetadataRepositoryAdapterImpl` ne sert plus que la
   recherche transverse (`ResultManager`), le stockage S3 `system.s3-model-blob-storage` n'a plus d'appelant
   (son drapeau est conservé, mesuré au port par `FeatureFlagsContractTest`, à retirer avec lui), et le dépôt
   hors contrat `POST /models/{id}/versions/{v}` n'existe plus.

### §2 — Les expériences `/api/v1/experiments` sont celles de MLflow ; un run de job y écrit par le proxy

1. **Une seule vérité, comme le registre.** Quand `graal.mlflow.url` est configuré,
   `system.mlflow.MlflowExperimentRepositoryAdapter` (`@Primary`) remplace le dépôt R2DBC des expériences :
   une expérience graal **est** l'expérience MLflow `<locataire>/<projet>/<nom>` (tags `graal.tenant`,
   `graal.project`), un run d'expérience **est** le run MLflow, ses métriques et paramètres sont ceux de
   MLflow. Ce que le client `mlflow` écrit par le proxy se lit dans `/api/v1/experiments/**`, et inversement
   (`MlflowExperimentsContextTest`). Sans MLflow (tests, poste sans conteneur), le dépôt R2DBC reste en place :
   les écrans et les balayages de droits n'en dépendent pas.
2. **Droits** : ceux du proxy, `/experiment/read|create|edit|delete` sur le projet. Lire un run demandait
   `/experiment/write`, une action qui n'existe pas au catalogue : c'est désormais `/experiment/read`. Les
   rôles de projet n'avaient **aucune** action `/experiment/*` (403 pour toute identité de projet) : le
   changelog IAM 1.5 les ajoute (Project Owner `/experiment/*`, Contributor lecture/création/édition, Reader
   lecture).
3. **Un run de job écrit dans MLflow sans secret à lui** : le jeton de run (ADR 0029, `grt1.`) est étendu aux
   chemins `/mlflow/<t>/<p>/api/2.0/mlflow(-artifacts)/**`, **seulement** depuis le cluster (une requête qui
   porte `X-Real-IP`, `X-Forwarded-For` ou `Forwarded` est passée par l'ingress et le refuse). L'init-container
   `pull-secrets-and-files` le demande à `POST /mlflow/<t>/<p>/run-token` avec le jeton de l'identité du job
   (droit `/experiment/read` sur le projet) et écrit `MLFLOW_TRACKING_URI` / `MLFLOW_TRACKING_TOKEN` dans
   `/workspace/secrets/mlflow.env`, sourcé par les gabarits python, bash et notebook. Le jeton porte la
   revendication `graal_job` : un `runs/create` reçoit d'office les tags `graal.job_id` / `graal.job_run_id`
   (ceux de l'appelant sont retirés, `graal.*` reste réservé), exposés en `ExperimentRun.job_id|job_run_id`
   (addition au contrat) — la console relie un run d'expérience au run de job qui l'a produit.

### §3 — MLflow est déployé et activé par défaut

1. `deploy/graal/values.yaml` : `mlflow.enabled: true`, image Harbor épinglée par condensé
   (`graal-runtime/mlflow`, SHA bbf97e28), base `mlflow` du chart postgres, artefacts S3 dans le bucket
   `graal-mlflow`, `--serve-artifacts` (les artefacts passent par le serveur, donc par le proxy : le client
   n'a jamais de clé S3). PSA restricted, rootfs en lecture seule, aucun Secret ni NetworkPolicy dans `deploy/`.
2. **dev et prod restent à `false` dans `values-<env>.yaml`** tant que le bucket RGW et les clés Infisical
   `MLFLOW_S3_ACCESS_KEY_ID` / `MLFLOW_S3_SECRET_ACCESS_KEY` (`/app`) n'existent pas : c'est un geste de
   Vincent, pas un défaut du chemin par défaut. Désactivé, l'API répond 501 `feature_disabled: mlflow` sur le
   registre et garde les expériences en PostgreSQL.
3. k3d (`dev/k3d/platform`) le déploie comme le chart : image construite par `build-images.sh mlflow`, bucket
   créé par `up.sh`, clés S3 de SeaweedFS. Preuve de bout en bout : `dev/smoke/mlflow-k3d.py` (un job bash
   journalise un run MLflow par le proxy avec le jeton de run, relu par le proxy et par l'API avec son
   `job_id`, enregistré au registre depuis `runs:/…`, passé en `Production`, archive zip relue).

### §4 — Le job `notebook` exécute un `.ipynb` comme un run (F3.4)

1. **Un type de job de plus, pas un service de plus.** `NotebookOptions` (`type: notebook`, addition au
   contrat) : `notebook` (chemin dans les fichiers du job) **ou** `source` (le `.ipynb` en ligne, 512 Kio au
   plus), `parameters` (objet JSON), `kernel` (défaut `python3`), `cell_timeout_seconds` (défaut 600),
   `experiment` (défaut `notebooks`). Le run part par le chemin commun (`KubernetesJobSchedulerAdapter`,
   ConfigMap `run.sh`, NetworkPolicy du run, PSA restricted) sur l'image `graal-runtime/jupyter` épinglée
   par condensé.
2. **Exécution par nbclient, paramètres à la papermill** : une cellule `injected-parameters` est insérée
   après la cellule taguée `parameters` (ou en tête), valeurs écrites par `repr` d'un JSON décodé — jamais
   interpolées dans le shell (base64 dans le modèle FreeMarker). nbclient plutôt que papermill : il est déjà
   dans l'image (dépendance de nbconvert), papermill n'apporte que l'injection, réécrite en vingt lignes.
3. **Sorties gardées** : le notebook exécuté (`executed-<nom>.ipynb`) et son rendu HTML vont dans les artefacts
   (`notebook/`) d'un run MLflow du projet (tag `notebook`, jamais `graal.*` : réservé, refusé par le proxy) quand `MLFLOW_TRACKING_URI` est présent (§2) ; le résumé (`mlflow_run_id`, cellules
   exécutées, dernière sortie, erreur) part dans la ligne `GRAAL_RUN_RESULTS` → `run.metadata.results`. Une
   cellule en erreur fait échouer le run (`failed`), avec le notebook partiel quand même journalisé.

### §5 — Une session interactive est un espace de travail `kernel` ; graal-api relaie chaque cellule

**Options** : (A) un pod de noyau propre aux sessions, avec ses droits, quotas, NetworkPolicy et arrêt sur
inactivité ; (B) un **espace de travail** (ADR 0028) de type `kernel` ; (C) Zeppelin, comme le legacy.
(C) est écartée (image non maintenue, un serveur par locataire, pas de PSA restricted). **(B)** est retenue :
tout ce que (A) devrait réécrire existe déjà et est prouvé pour les espaces.

1. **`POST /sessions`** crée un espace `kernel` (`WorkspaceManager.createWorkspace` : droit
   `/workspace/create` ou `/project/edit`, quotas du locataire, NetworkPolicy « entrée depuis graal-api
   seulement », arrêt sur inactivité) puis la ligne `s_system.session` (changelog job 1.14, renuméroté à l'intégration du 2026-10-14). Paramètres du
   contrat legacy (`workspace_name`, `infrastructure_id`, `instance_type`), plus `project_id` et `kernel`
   (additions).
2. **Le pod** : l'image `graal-runtime/jupyter` (déjà épinglée, déjà PSA restricted), commande
   `python3 /opt/graal/graal_kernel_server.py`. Ce serveur (bibliothèque standard + `jupyter_client`, livré
   dans le jar de graal-api, monté depuis une ConfigMap `ws-<sig40>-kernel` en lecture seule, possédée par
   le Deployment) démarre UN noyau et expose `POST /execute|/interrupt|/restart` et `GET /health` sur 8080.
   Il exige `Authorization: token <identifiant dérivé de l'espace>` (`WorkspaceKeys.toolCredential`,
   HMAC du secret des espaces) : seul graal-api le connaît, et seul graal-api joint le pod. Aucun CRD, aucun
   opérateur, aucune image nouvelle.
3. **`POST /sessions/{id}`** exécute, **dans graal-api** (`KubernetesKernelAdapter`, amont
   `platform.workspace.upstream`) : une cellule (`Content-Type: …sessioncell+json`, `{code, timeout_seconds}`,
   1 Mio et 3 600 s au plus) ou un DAG low-code (le corps legacy, traduit en pandas par le moteur low-code,
   `src/code.py`). Droit : **ouvrir** l'espace (`/workspace/edit` ou `/project/edit`) — exécuter du code,
   c'est l'ouvrir. Le jeton de l'utilisateur ne quitte jamais graal-api. Réponse : statut, compteur,
   sorties nbformat (`SessionResult`). Chaque exécution compte comme activité de l'espace.
4. **`GET /sessions`**, **`GET /sessions/{id}`** (statut du pod de l'espace en chaîne JSON, comme le legacy ;
   la session entière avec `Accept: …session+json`), **`DELETE /sessions/{id}`** (supprime l'espace, donc le
   pod, la ConfigMap et la NetworkPolicy, puis la ligne). Sans droit de lecture sur l'espace : 404, la liste
   la filtre.
5. **Pannes** : noyau injoignable ou en erreur → 503 `SERVICE_UNAVAILABLE` ; code refusé par le noyau → 400
   `SESSION_INVALID`. Les sessions n'ont pas de drapeau à elles : elles exigent ce qu'exigent les espaces
   côté API — la clé des espaces (`GRAAL_PLATFORM_WORKSPACE_PROXY_COOKIE_SECRET`, clé `WORKSPACE_SESSION_KEY`
   d'Infisical) et l'image `api.runtimeImages.kernel` —, sinon 501 `feature_disabled` ; mais **pas** le DNS
   wildcard ni `workspaces.enabled` du chart : aucun navigateur ne joint le pod d'une session.
6. **L'objection du 2026-10-06** (`backend/CLAUDE.md`, « Opérations du repli 501 tranchées » : poser les
   sessions sur les espaces obligerait graal-api à « piloter un interpréteur dans le pod d'un
   utilisateur », l'inverse de l'ADR 0028) visait le modèle legacy : un Zeppelin permanent, piloté par un
   jeton de SERVICE. Ici le pod est l'espace DE l'utilisateur (ses droits, son quota), graal-api n'y
   relaie que ce que l'utilisateur a le droit d'y exécuter (le droit d'ouvrir l'espace, le même que celui
   du relais Jupyter de l'ADR 0028), et aucun jeton de service n'y entre : c'est le relais de l'ADR 0028
   appliqué à une API au lieu d'une interface web. L'aperçu d'un DAG (F2.4) reste aussi possible sur un
   run éphémère ; la session en est la version interactive.

### §6 — Six outils MCP de plus (58 → 64), amendement du compte de l'ADR 0033

`web/apps/mcp/src/tools/ml-sessions.ts` : en lecture `list_sessions` ; en écriture `create_session`,
`run_session_cell` (exécute du code dans le noyau, avec les droits de l'espace de la session),
`register_model_version` (crée le modèle du projet au besoin, puis la version depuis `runs:/…` ; une
source hors de `runs:/`, `mlflow-artifacts:/`, `models:/` est refusée avant le réseau) et
`set_model_version_stage` (étape, alias) ; destructif, enregistré seulement avec
`GRAAL_MCP_ALLOW_DESTRUCTIVE=1` : `delete_session`. Comptes : **42 lectures, 22 écritures dont
5 destructives, 64 outils, 59 par défaut** (`test/contract.test.ts`). `list_models` rend aussi
`project_id`, et pour une version `source`, `run_id`, `experiment_id`, `stage`, `aliases`, `status`.
Le job notebook n'a pas d'outil propre : un agent passe par l'API (`create_job` reste borné aux types
python, spark, lowcode et bash de l'ADR 0012).

## Conséquences

- Les 3 opérations `updateModel`, `createModelVersion`, `updateModelVersion` quittent le repli 501
  (`operations-sans-routeur.txt`), et les 8 autres du tag `model` cessent de répondre 501 dès que MLflow est
  configuré.
- Le registre de modèles a la disponibilité de MLflow : MLflow tombé, le registre répond 503 (pas les
  autres fonctions).
- Les expériences ont la disponibilité de MLflow quand il est configuré (503 s'il tombe) ; sans lui, elles
  restent dans PostgreSQL. Les expériences déjà écrites en base ne sont **pas** migrées vers MLflow à
  l'activation (non mesuré : combien il y en a sur dev et prod ; MLflow y est encore désactivé).
- Un run de job n'a besoin d'aucun secret MLflow : son jeton de run suffit, et ne sort pas du cluster.
- Les 5 opérations `/sessions` quittent le repli 501 ; une session coûte un espace de travail (quota
  `workspaces`) et s'arrête comme lui sur inactivité. Le noyau tourne dans l'image jupyter : les
  bibliothèques d'une session sont celles de cette image (plus ce que la cellule installe dans le pod).
- Les droits du registre sont ceux des expériences : on ne peut pas donner « lire les modèles mais pas les
  expériences » d'un projet. Assumé (D3) ; des rôles `/model/*` dédiés resteraient une addition possible.

## Preuves

- `ModelRegistryContextTest` (vrai contexte, MLflow simulé) : création, liste, PATCH, version depuis son run,
  étape et alias (champ et convention console), archive zip relue entrée par entrée, renommage, suppression ;
  refus (Carole sans affectation : absent ou 403 ; Bob d'un autre locataire : absent ; source d'un autre projet
  ou arbitraire : 400) ; visibilité croisée avec le proxy.
- `ModelManagerTest` (règles), `MlflowNamesAgreementTest` (conventions partagées), `OpenApiContractCoverageTest`.
- §2 : `MlflowExperimentsContextTest` (expérience et run écrits par le proxy, relus par l'API avec leur
  `job_id`, et inversement), `RunTokenChainTest` (jeton de run accepté sur `/mlflow/…/api/2.0/mlflow/**`
  depuis le cluster, refusé derrière l'ingress et sur `/run-token`), `GoldenTemplatesTest`
  (`mlflow.env` dans les gabarits).
- §3 : `deploy/check-charts.sh` (rendu avec `mlflow.enabled: true`) ; run réel sur k3d,
  `dev/smoke/mlflow-k3d.py` (bilan `dev/data/mlflow-k3d/bilan.json`, consigné dans
  `docs/strategie/registre-des-ecarts.md`, F7.3).
- §4 : `TemplateComplianceTest#notebookJobIsCompliantAndInert` (PSA restricted, valeurs de l'utilisateur
  inertes), `NotebookJobValidationTest`, `GoldenTemplatesTest` ; run réel sur k3d,
  `dev/smoke/notebook-session-k3d.py` (étape 1).
- §5 : `SessionContextTest` (vrai contexte : cellule et DAG relayés au noyau simulé avec l'identifiant
  dérivé de l'espace, jamais le jeton de l'utilisatrice ; Carole et Bob : 404, rien n'atteint le noyau ;
  création refusée sans `/workspace/create`), `TemplateComplianceTest#aKernelWorkspaceIsCompliant`,
  `OpenApiContractCoverageTest` (les 5 `/sessions` hors du repli), balayages des droits ; run réel sur
  k3d, `dev/smoke/notebook-session-k3d.py` (étape 2 : pod PSA restricted, état conservé entre deux
  cellules, erreur Python rendue en résultat, suppression complète).

## Ce qui ferait changer d'avis

- Un besoin de droits **distincts** sur les modèles et les expériences d'un même projet (lecteur des modèles
  seulement, pour une équipe d'exploitation) : rôles `/model/*` à ajouter au catalogue, vérifiés en plus des
  droits d'expérience, par le proxy comme par l'API.
- Un registre qui doive survivre à MLflow (changement de serveur de suivi) : le port `ModelRegistryAdapter`
  est l'endroit où brancher un autre magasin, sans toucher au contrat ni au domaine.
