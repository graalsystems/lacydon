# ADR 0063 — Le serving revient : un Deployment et un Service par endpoint dans graal-run, MLServer derrière un garde Envoy, appelé seulement par graal-api

**Date** : 2026-10-11 · **Statut** : proposée (lot L03 du programme « graal complet », décision technique tranchée
par le lot, à valider par Vincent à la revue) · **Portée** : `backend/app` (`KubernetesEndpointSchedulerAdapter`,
`EndpointManager`, `ServingModelHandler`, `EndpointKeys`, gabarits `endpoint.*.yaml.ftl`, `DisabledAdapters`),
`backend/protocol` (`Endpoint` : `model_id`, `model_version`, `replicas` ; réponses de `callProxyInfer` et
`callProxyMetadata`), `web/apps/console` (écrans des endpoints), `web/apps/mcp` (cinq outils), `deploy/graal`
(images `mlserver` et `unit-guard`) · **S'appuie sur** l'[ADR 0018](0018-graal-orchestre-ses-runs-sans-crd.md)
(aucune CRD), l'[ADR 0019](0019-une-networkpolicy-par-run.md) (NetworkPolicy par run) et l'[ADR 0042](0042-notebooks-sessions-et-modeles-sur-mlflow.md)
(registre de modèles sur MLflow)

## Contexte

`EndpointSchedulerAdapter` répondait 501 depuis le chantier C3 (2026-09-27) : son seul adaptateur créait un
`InferenceService` KServe, une CRD de cluster que l'ADR 0018 exclut. Le contrat, la table `s_system.endpoint`,
`EndpointManager`, les écrans de la console et l'image `graal-runtime/mlserver` (MLServer 1.7.1, runtimes
sklearn, xgboost, lightgbm et mlflow, sans Alibi sous BSL) existaient ; il manquait ce qui sert un modèle.
Un endpoint pointait vers une « librairie » déposée, sans lien avec le registre de modèles.

Quatre contraintes cadrent la solution : pas de CRD ni d'opérateur (ADR 0018) ; `graal-run` en PSA
`restricted` et sans Secret (règle 4 du dépôt) ; une NetworkPolicy par charge (ADR 0019) ; et le registre de
modèles est celui de MLflow depuis l'ADR 0042.

## Décision

1. **Un endpoint sert UNE version du registre** : `model_id` (`<projet>.<nom>`, l'identifiant de l'ADR 0042)
   et `model_version`, à `replicas` répliques (0 à 10 ; 0 = arrêté). Les trois champs sont ajoutés au
   schéma `Endpoint` (additif) et à la table (changelog `1.13-endpoint-model`). Le modèle, sa version, le
   type et le type d'instance ne changent plus après la création (400 `ENDPOINT_INVALID`) : on recrée
   l'endpoint. Un modèle d'un autre projet est refusé (400), une version absente aussi, et la version doit
   se lire **sous le droit de l'appelant** (`ModelManager.findModelVersion`) : on ne sert pas ce qu'on ne
   peut pas lire. Un type hors `mlflow`, `sklearn`, `xgboost`, `lightgbm` répond 501 avant toute écriture.
2. **Objets** (`KubernetesEndpointSchedulerAdapter`), dans `graal-run`, nommés `ep-<sig40(id)>` (DNS-1035),
   étiquetés `tenant_id`, `project_id`, `endpoint_id`, `graal.systems/run-id` :
   - un **Deployment** de trois conteneurs, tous en lecture seule, non-root, `drop: ALL`, seccomp
     `RuntimeDefault`, `automountServiceAccountToken: false`, compte `graal-runner` : l'init
     **`fetch-model`** (image `mlserver`, Python `-I`) télécharge l'archive de la version et écrit
     `model-settings.json` (runtime `mlserver_mlflow.MLflowRuntime`) ; **`server`** (MLServer) écoute sur
     `127.0.0.1:8080` seulement ; **`guard`** (image `unit-guard`, Envoy 1.39) est le seul port du pod
     (8443) ;
   - un **Service** `ep-…:8443` ;
   - une **NetworkPolicy** par endpoint (même gabarit que les runs et les espaces, ADR 0019) : entrée depuis
     les seuls pods `graal-api` du namespace de la plateforme, sortie vers le DNS et graal-api.
   La mise à l'échelle est un `PATCH` de `spec.replicas` ; la suppression efface par étiquettes. Le statut
   se lit sur le Deployment et ses pods : `stopped` (0 réplique), `failed` (image introuvable, boucle de
   redémarrage), `running` (toutes les répliques prêtes), `starting`, sinon `unknown` — et la lecture d'un
   endpoint ne dépend pas du cluster (un cluster muet donne `unknown`, pas une erreur).
3. **Aucun Secret dans graal-run : deux identifiants DÉRIVÉS par endpoint** (`EndpointKeys`, HMAC-SHA256 de
   la clé `graal.secrets.salt-key` déjà présente, par usage, locataire et endpoint) :
   - **MODEL**, passé à `fetch-model` dans son environnement : présenté en `X-Graal-Endpoint-Token` à la
     route **hors contrat** `GET /serving/<locataire>/<endpoint>/model.zip` (`ServingModelHandler`, publique
     au filtre de sécurité, comme `/mlflow`). Faux, absent, endpoint inconnu ou sans modèle : 404 sans dire
     lequel. L'archive est lue sous l'identité SYSTÈME du locataire : le droit de l'utilisateur sur le
     modèle a été vérifié à la création. Un en-tête dédié, pas `Authorization` : la chaîne de sécurité y
     chercherait un JWT ;
   - **SERVE**, inscrit dans la configuration d'Envoy : le garde n'admet que `Authorization: Bearer <SERVE>`,
     le **retire** avant MLServer, et répond 401 à tout le reste. Seul graal-api sait le recalculer.
   Comparaisons en temps constant. Une fuite d'un identifiant ne vaut que pour UN endpoint et UN usage.
4. **graal-api est le relais, et le seul appelant** : `POST /projects/{p}/endpoints/{e}/proxy/infer` et
   `GET …/proxy/metadata`, sous le droit de **lecture** de l'endpoint (interroger un modèle, c'est lire ce
   qu'il sait). Le corps (un objet JSON, sinon 400) part vers `http://ep-…​.graal-run.svc:8443` : des tenseurs
   du protocole V2 (`inputs` de `{name, shape, datatype}`) vers `/v2/models/model/infer`, toute autre forme
   (`dataframe_split`, `dataframe_records`, `instances`) vers `/invocations` de MLflow. Un 4xx du modèle
   revient en 400 `ENDPOINT_INFERENCE_INVALID` avec son message ; un pod absent, arrêté ou en erreur rend
   503 (`ServiceUnavailableException`), à réessayer. `public_url` vaut la route relayée : le pod n'est
   jamais exposé, ni par Ingress ni par la passerelle d'applications.
5. **Images** : `graal-runtime/mlserver` et `graal-runtime/unit-guard`, tirées par digest
   (`GRAAL_RUNTIME_IMAGE_MLSERVER`, `GRAAL_RUNTIME_IMAGE_UNIT_GUARD`, défauts au SHA `9ff29ca0` publié par la
   CI) ; une image absente rend 501 `runtime-image/<nom>` à la création.
6. **Surfaces** : la console choisit une version parmi celles des modèles du projet (option
   `<model_id>@<version>`), règle les répliques dans la définition, et l'onglet « Tester » envoie une
   requête à la forme MLflow. Le serveur MCP gagne cinq outils (amende l'[ADR 0033](0033-catalogue-mcp-gabarits-espaces-social.md)) :
   `list_endpoints`, `get_endpoint` (et la signature du modèle), `predict` (lecture : sans effet),
   `create_endpoint`, `scale_endpoint` (écritures notifiées, 0 arrête — réversible, donc pas destructif).
   Aucun outil ne supprime un endpoint. Catalogue : 63 outils, 44 lectures, 19 écritures, 4 destructifs.

## Conséquences

- `EndpointSchedulerAdapter` sort de `DisabledAdapters` ; ses huit opérations répondent.
- Le Role de graal-api dans `graal-run` doit permettre `deployments` create/patch/delete, `services`
  create/delete et `networkpolicies` create/delete : le miroir k3d les a (`20-role-graal-scheduler.yaml`),
  et ce sont les verbes des espaces de travail (Deployment + Service + NetworkPolicy). Le `patch` des
  Deployments sur le paved road (`platform/graal-runtime`) n'est **pas vérifié** par ce lot.
- **Pas d'autoscaling** : `replicas` est fixé par l'utilisateur. Un HPA est un objet que le chart ne pose
  pas (et que graal-api n'a pas le droit de créer) ; c'est une décision à part.
- **Un seul modèle par pod** et pas de lot GPU : `instance_type` fixe CPU et mémoire du conteneur `server`.
- Le relais passe par graal-api : le débit d'inférence d'un endpoint est borné par celui de graal-api
  (`graal.serving.timeout`, 60 s par défaut ; réponses jusqu'à 16 Mio). Un trafic de production massif
  demanderait une exposition directe authentifiée, qui n'est pas dans cette décision.
- Les métriques CPU/mémoire d'un endpoint viennent de l'échantillonneur de l'ADR 0053 (PR #75) (étiquette
  `endpoint_id`), une fois les deux PR fusionnées.

## Preuves

- `EndpointTemplateComplianceTest` (PSA des trois conteneurs, garde, NetworkPolicy, statut, chemin d'inférence),
  `TemplateComplianceTest`, `ServiceNamesAreDns1035Test` ;
- `ServingContextTest` (vrai contexte, MLflow simulé, garde simulé) : création refusée avant toute écriture
  (champs, modèle d'un autre projet, version absente, répliques, type non servi, droit), lecture et statut
  `unknown`, champs immuables, relais avec l'identifiant SERVE vers `/invocations` et `/v2/…`, erreur du
  modèle en 400, refus sans droit sans relais, archive du modèle refusée sans le bon identifiant MODEL ;
  `EndpointManagerChecksTest` ;
- console : `endpoint-forms.test.ts`, `l5-handlers.test.ts`, `handlers.contract.test.ts`, smoke
  `e2e/l5-admin.spec.ts` (« endpoints de serving ») et captures `docs/design/routes/l5-endpoint*.png` ;
- MCP : `test/tools-more.test.ts` (« endpoints de serving »), `test/audit.test.ts`, `test/contract.test.ts` ;
- **run réel sur k3d** : `dev/smoke/serving-k3d.py` (un run graal entraîne un modèle et le journalise dans
  MLflow, l'API le verse au registre, un endpoint le sert, la prédiction revient par l'API, le garde rend 401
  sans identifiant, 0 réplique → `stopped` et 503, suppression sans reste) — résultat consigné ci-dessous.

### Run k3d

_À consigner._

## Mise à jour du 2026-10-19 — `tfserving` et `torchserve` servis (branche `feat/serving-tfserving-torchserve`)

Le legacy les servait par KServe ; ils prennent ici la MÊME enveloppe (Deployment, Service, NetworkPolicy,
garde, relais), et ne répondent plus 501 `endpoints/<type>`. Le reste de la décision est inchangé.

- **Images** : `graal-runtime/tfserving` (TF Serving 2.20.0) et `graal-runtime/torchserve` (TorchServe 0.12.0,
  projet amont archivé), SHA `33c100ea`, par digest (`GRAAL_RUNTIME_IMAGE_TFSERVING`, `…_TORCHSERVE`,
  `api.runtimeImages.{tfserving,torchserve}`). L'init `fetch-model` reste dans l'image `mlserver` (Python),
  exigée pour tous les types ; une image absente rend 501 `runtime-image/<nom>`.
- **Ce que l'archive de la version doit contenir** : pour `tfserving`, un SavedModel (`saved_model.pb`, le moins
  profond), posé en `/models/model/<version>` (le nom du répertoire s'il est numérique, sinon `1`) ; pour
  `torchserve`, une archive `.mar` (torch-model-archiver, la moins profonde), posée en `/models/model.mar` et
  chargée sous le nom `model` (`--models model=model.mar`). Sinon `fetch-model` échoue en le disant.
- **Relais** : TF Serving `POST /v1/models/model:predict` (les formes MLflow `dataframe_split` /
  `dataframe_records` traduites en `instances`, les tenseurs V2 en `inputs` en colonnes remis à leur `shape`,
  `instances` / `inputs` natifs inchangés) et `GET /v1/models/model/metadata` ; TorchServe
  `POST /predictions/model` (corps inchangé, c'est le handler qui le lit ; une réponse non objet est rangée sous
  `predictions`, le contrat rend un objet) et `GET /models/model` — la seule route de l'API de gestion
  (127.0.0.1:8081) que le garde ouvre, en `GET` exact.
- **Écart assumé** : TF Serving n'a aucune option d'adresse d'écoute ; son REST écoute sur `0.0.0.0:8080`. Le
  Service ne porte que 8443 (le garde), mais la NetworkPolicy de l'endpoint n'ouvre pas par port : graal-api (et,
  tant que la NetworkPolicy de base de la plateforme hôte ouvre l'intra-namespace de `graal-run`, tout pod de `graal-run`) peut joindre
  8080 sans l'identifiant SERVE — prédiction et métadonnée seulement, aucune écriture.
- **Preuves** : `EndpointTemplateComplianceTest` (PSA des trois conteneurs pour chaque type, image du serveur,
  garde TorchServe, 501), `EndpointRelayByServerTest` (chemins, traductions, réponses, par serveur) ;
  **rejeu docker local des Deployments rendus** (images `33c100ea`, racine en lecture seule, `--cap-drop=ALL`,
  uid 10001, garde dans l'espace réseau du serveur) : TF Serving `[2.5, 3.0, 4.5]` par le garde, 401 sans
  identifiant, 400 du modèle ; TorchServe `21.0`, modèle nommé `model`, `PUT`/`DELETE` de gestion → 404 par le
  garde. **Pas de run sur un cluster** (k3d ni dev).

## Ce qui ferait changer d'avis

- Un besoin d'**autoscaling** (sur la charge ou à zéro) : il faudrait un HPA, donc un droit de plus pour
  graal-api et une décision sur qui le pose, ou une mise à l'échelle par graal-api lui-même.
- Un **trafic d'inférence** qui sature graal-api : exposition directe par la passerelle d'applications, avec
  un jeton graal vérifié au garde (le garde sait déjà retirer l'en-tête).
- Des modèles qui ne tiennent pas dans MLServer (LLM, GPU) : un autre runtime, sous la même enveloppe
  (Deployment, Service, garde, relais).
