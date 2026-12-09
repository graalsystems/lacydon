# ADR 0102 — Des workflows complets : étapes d'appel (HTTP, agent, inférence, catalogue), capteurs, approbation, sorties d'étapes, éventail, verrous

**Date** : 2026-11-03 · **Statut** : proposée · **Portée** : `backend/app` (`WorkflowDag`, `WorkflowCondition`,
`WorkflowTemplate`, `WorkflowEngine`, `scheduler/planning/steps/*`, `WorkflowManager`, `WorkflowHandler`), contrat
`merged.yaml` (additions), changelog `job-updates-2026-11-03-workflow-steps`, `web/apps/mcp`, `web/apps/console`
· **S'appuie sur** l'[ADR 0046](0046-l-orchestration-vit-en-base-workflows-reprises-rattrapage-declencheurs.md)
(moteur en base), l'[ADR 0071](0071-connexions-de-donnees-d-un-projet.md) (connexions), l'[ADR 0063](0063-serving-par-deployment-et-relais-graal-api.md)
(serving), l'[ADR 0080](0080-passerelle-llm-rag-et-agents-gouvernes.md) (passerelle LLM, RAG)

## Contexte

Le moteur de l'ADR 0046 tient l'état en base, reprend, planifie, rattrape et déclenche. Mais au 2026-11-03,
comparé à Airflow, Prefect, Dagster, Kestra et Argo Workflows, il manquait :

1. **les sorties d'une étape dans la suivante** : seule une `ConditionTask` lisait les résultats publiés
   (`GRAAL_RUN_RESULTS`) ; aucun paramètre d'étape ne pouvait les recevoir ;
2. **les étapes qui ne sont pas un pod** : appel d'API, appel d'un agent, inférence, catalogue (OpenMetadata,
   déjà utilisé par client360) — il fallait écrire un job bash avec `curl` ;
3. **les attentes sur condition** (capteurs : un objet arrive, une API répond, un autre job a réussi) et
   l'**approbation humaine** ;
4. **l'éventail dynamique** (une étape par élément d'une liste, N à la fois), un **plafond de parallélisme** par
   run, des **verrous nommés** entre workflows (le cas `extract` / `extract-contrats` d'client360, reporté en
   v1.1 par `docs/design/client360-sur-graal.md` L2 §2) ;
5. une **étape sur une autre infrastructure** que celle du run ;
6. des **paramètres déclarés** (type, défaut, obligatoire, valeurs permises), une **validation** sans écriture, et
   dans la console un éditeur qui ne savait relier une étape qu'à UNE précédente.

## Décision

### 1. Sorties d'étape et gabarits

- Chaque tentative porte ses **`outputs`** (colonne `jsonb`, 64 Kio au plus, exposée par `WorkflowRunStep`) : les
  résultats publiés par un job ou un script (recopiés du run à la fin de l'étape), la réponse d'une étape d'appel,
  l'observation d'un capteur, la décision d'une approbation, la liste des sorties des éléments d'un éventail.
- **Expressions** (grammaire FERMÉE de `WorkflowCondition`, étendue) — références :
  `steps.<étape>.status|outputs|results|error`, `params.<nom>`, `item`, `item_index`, `run.id|name|logical_date`,
  `workflow.id|name`, `attempt`, `response.status|body|headers` (capteur et appel HTTP) ; chemins `.clé`, `["clé"]`,
  `[0]` ; fonction `len(x)`. `results` reste l'alias historique d'`outputs`.
- **Gabarits** `{{ expression }}` dans les champs marqués « template » du contrat (paramètres de job, de script,
  de sous-workflow ; chemin, requête, en-têtes et corps HTTP ; prompt ; FQN ; préfixe ; `for_each`). Filtres :
  `| json` (sérialise), `| default('x')`, `| urlencode`. Une chaîne vaut elle-même, un nombre ou un booléen leur
  écriture JSON, un objet ou une liste leur JSON, `null` la chaîne vide. Un champ qui n'est qu'un seul `{{ … }}`
  garde la valeur typée (`for_each`, `input`).
- **Rien n'est exécuté** : ni Jinja, ni SpEL, ni shell. Une étape citée doit être un ANCÊTRE de l'étape (vérifié à
  l'écriture) ; `item` n'existe que dans une étape à `for_each`. Un gabarit n'est jamais interpolé dans le TEXTE
  d'un script : un script reçoit ses valeurs par `GRAAL_WORKFLOW_PARAMETERS`.

### 2. Nouveaux types d'étape (exécutés par graal-api, sans pod)

| Type | Ce qu'il fait |
|---|---|
| `http` | Appel d'une API par une **connexion `http` du projet** (base, secret, CIDR permis par `graal.connections.allowed-cidrs`) ou une URL **publique** (`DestinationPolicy.STRICT`). Statuts attendus, condition de succès sur la réponse |
| `agent` | `llm` : complétion par la passerelle LLM (budget du projet, masquage), ancrée sur un index RAG ; `a2a` : un agent Agent2Agent (`message/send` puis `tasks/get`). ~~`agentic_platform` : un *work item* dans graal Agentic Platform~~ — **retiré le 2026-11-12, §7** |
| `inference` | `endpoint` (serving du projet, relais ADR 0063), `llm` (passerelle), `openai` (serveur compatible : vLLM, TGI, Ollama…), `kserve_v2` (Triton, KServe, MLServer) |
| `catalog` | OpenMetadata : `run_ingestion` (et attente), `get_entity`, `check_quality` (échoue au-delà de `max_failures`), `add_lineage` |
| `wait` | Capteur : `http` (jusqu'à une condition), `object` (objets sous un préfixe d'un bucket), `run` (un run réussi d'un job ou workflow du projet depuis le début du run) ; `poke_interval_seconds`, `soft_fail` |
| `approval` | Attente d'une décision humaine : `POST /workflows/{id}/runs/{runId}/steps/{étape}/decision` ; `approvers` facultatif, `on_timeout` |

**Exécution** : une étape externe est une tentative `running` que le moteur fait avancer à chaque tic (leader).
Un appel part **détaché** du tic (jamais bloquant pour les autres runs), sous un **bail** (`lease_until`) qui
empêche deux appels simultanés ; ses états intermédiaires (identifiant du *work item*, de la tâche A2A, du run
d'ingestion) sont écrits dans `state` avant l'attente suivante (`next_poll_at`). Un appel de DÉMARRAGE perdu
(graal-api arrêté pendant l'appel, bail échu sans résultat) fait échouer la tentative — **au plus une fois**,
comme une tentative de job réservée sans run (ADR 0046 §2) — et la reprise (`retries`) s'applique. Les
interrogations de statut sont idempotentes et reprises.

**Sécurité** : aucune destination n'est libre. Une connexion désigne l'hôte (déclaré par qui édite le projet) et
porte son secret (lié au projet et à l'hôte, ADR 0071) ; une URL brute doit être publique ; `Authorization`,
`Cookie`, `Host`, `Proxy-*` sont refusés en en-tête ; pas de redirection suivie ; réponse lue sur 1 Mio au plus,
64 Kio gardés. Les droits sont vérifiés à l'écriture ET au lancement, sous l'autorisation du lanceur
(`WorkflowManager#checkTasks`) : connexion du projet (`/project/edit`, le droit d'utiliser une connexion),
endpoint (`/endpoint/read`), index RAG et passerelle (`/llm/use` du projet, au lancement), bucket
(`/bucket/read`), job ou workflow observé (`/job/read`, `/workflow/read`), infrastructure ou device d'une étape
(`/infrastructure/read`, `/device/read`), et toujours `/run/create` sur le projet. Les appels partent ensuite
sous l'identité système du locataire, comme les runs d'étape.

### 3. Éventail, parallélisme, verrous, cible par étape

- **`for_each`** sur toute étape (sauf `approval`, jalons, `condition`, `error`) : la liste est rendue au lancement
  de l'étape (1 000 éléments au plus), une tentative `<étape>[i]` par élément, `max_parallel` à la fois (défaut 4,
  64 au plus), reprises par élément ; l'étape réussit si tous les éléments réussissent, ses sorties sont
  `{"items": [...]}`.
- **`max_parallel_tasks`** (workflow) : étapes en vol à la fois dans un run. **Absent : 16** depuis le 2026-11-05
  (`graal.system.workflow-runner.max-parallel-tasks-default`, `GRAAL_WORKFLOW_MAX_PARALLEL_TASKS_DEFAULT`) ; un workflow
  peut demander jusqu'à 256. Sans borne, un `for_each` de 500 éléments lançait 500 runs, refusés au-delà du quota du
  locataire : des étapes en échec au lieu d'une file.
- **`lock`** (étape) : verrou nommé du projet ; une étape attend tant qu'une autre étape `running` du même projet
  tient le même verrou (lu en base au tic, sous le leader unique ; une course de deux leaders simultanés reste
  théoriquement possible, comme le dit l'ADR 0046).
- **`infrastructure_id` / `device_id`** (job, script) : la cible de l'étape remplace celle du run.

### 4. Définition

- **`inputs`** : paramètres déclarés (`string`, `number`, `boolean`, `json`, `date`), défaut, obligatoire, `enum` ;
  vérifiés au lancement (400 `WORKFLOW_INVALID` qui nomme le paramètre), défauts posés dans le run.
- **`POST /projects/{projectId}/workflows/validate`** : la validation complète sans écriture (`valid`, `errors`,
  `levels`).
- **`position`** d'une étape et **`description`** : pour l'éditeur graphique de la console, sans effet sur
  l'exécution.

### 5. Revue sécurité du 2026-11-03 (appliquée)

- **Armement sous contrôle** : créer ou modifier un déclencheur, créer un backfill qui vise un workflow rejoue le contrôle
  des étapes d'un lancement manuel SOUS L'APPELANT (`WorkflowManagerInputPort#checkLaunchable`) — ces runs partent
  ensuite sous l'identité système ; sans ce contrôle, `/run/create` seul suffisait à faire employer une connexion, la
  passerelle LLM ou un bucket par ce détour (le défaut existait déjà pour les étapes job).
- **Sorties caviardées** : la valeur de toute clé au nom de secret (`token`, `secret`, `password`, `authorization`,
  `api_key`, `credential`, `cookie`, `private_key`) devient `***` avant l'écriture, à toute profondeur — un lecteur du
  workflow lit les sorties sans avoir les droits avec lesquels l'appel a été fait.
- **Pool d'appels dédié** (`workflow-step-calls`, 32 fils, file de 10 000) : une destination lente ne sature pas le
  `boundedElastic` dont dépend le reste de graal-api ; un délai Reactor interrompt le fil, donc la lecture du corps.
- **Approbation humaine** : approbateurs FIGÉS dans l'état de l'étape à son démarrage ; ~~un jeton machine (application,
  agent, serveur MCP) ne décide que s'il est nommé parmi eux~~ ; corps de la décision lu après le droit.
  **Amendé le 2026-11-12 (livrable G5', critère d'indépendance IND-8 : aucun produit ne décide une validation humaine
  de l'autre)** : un auteur pouvait nommer une Application (compte machine `client_credentials`) dans `approvers`, et
  le jeton de cette Application décidait alors l'approbation. Désormais un jeton machine — Application, identité de
  job, agent, device, serveur MCP en mode Application — ne décide **jamais** (403), nommé ou non ; et un `approvers`
  qui nomme une Application ou une identité de job du locataire est refusé (400 `WORKFLOW_INVALID` qui le nomme) à
  l'écriture, à la validation, au lancement et au rejeu (`WorkflowManager#checkApprovers`, dans `checkTasks`). Un
  workflow écrit avant garde son étape en attente d'une personne et ne se relance plus tant que la liste n'est pas
  corrigée. Preuves : `WorkflowStepsContextTest#approversNeverNameAMachineAccount`, `#aMachineTokenNeverDecides`.
- **Valeurs échappées** : dans le `path` d'un appel ou d'un capteur, une valeur rendue est un segment encodé (jamais un
  `/`, `?`, `..` à elle) ; dans un corps JSON, l'intérieur d'une chaîne JSON. `| json` et `| raw` restent explicites.
- **Pas d'oracle** : pour un capteur `run`, le droit de lire passe avant la recherche, un seul message.

**Durcissement du 2026-11-04** : le client des étapes (`WorkflowHttp`, Apache HttpClient 5) résout le nom UNE fois,
contrôle CHAQUE adresse obtenue (une seule interdite suffit à refuser) et se connecte à ces adresses-là, sans seconde
résolution : la fenêtre de rebinding DNS est fermée (le certificat TLS reste vérifié contre le nom) ; une URL brute ne vise
que les ports 80 et 443 ; chaque appel a une échéance globale (annulation au-delà, un corps servi au compte-gouttes ne
retient plus un fil) ; au plus `graal.system.workflow-runner.calls-per-tenant` (8) appels en vol par locataire et par
réplique, les suivants attendent le tic d'après.

**Décisions du 2026-11-05 (Vincent)** :

1. **IP de sortie partagée.** Les appels des étapes partent de l'IP de graal-api, commune à tous les locataires d'un
   déploiement. Auto-hébergé : rien à faire, une installation sert un client. SaaS : **une liste blanche d'IP n'est pas
   une frontière entre locataires** — une API tierce se protège par le secret de la connexion (jeton, mot de passe,
   mTLS), jamais par l'IP seule ; c'est écrit ici et dans le registre des écarts. Une IP de sortie dédiée par locataire
   (proxy de sortie par locataire) sera une option payante, construite à la première demande d'un client.
2. **`max_parallel_tasks` absent = 16** (§3), réglable par la plateforme.
3. **Un cron sans infrastructure est refusé partout.** `WorkflowDag#checkWritable` refuse en 400 `WORKFLOW_INVALID` un
   workflow planifié par cron sans `infrastructure_id` ni `device_id` : création, modification, apply par nom et
   `POST …/workflows/validate`, donc la console, l'API et le serveur MCP (qui pose l'infrastructure exposée par défaut).
   Avant, l'enregistrement passait et chaque échéance finissait en 400. L'import Oozie d'un coordinateur prend
   `infrastructure_id` (champ additif du contrat, exigé pour appliquer ; `import_oozie` le résout comme `run_job`).
   L'éditeur de la console présélectionne la seule infrastructure utilisable du locataire et son message mène au champ.
   **Même jour, suite** : la cible d'un cron se LIT par qui la pose (`ScheduleTarget`, jobs et workflows : création,
   modification qui change la cible, `validate`) — `/infrastructure/read` ou `/device/read`, sinon 400 qui la nomme. Les
   échéances partent sous l'identité système : sans ce contrôle, `/workflow/edit` ou `/job/edit` suffisait à faire tourner
   des runs sur une infrastructure que l'auteur ne peut pas viser à la main. Chart : `api.workflowMaxParallelTasksDefault`
   (vide = 16, refus hors 1-256).
Même jour : un webhook de `on_alert` (alerte SLA) ne recevait ni `id` ni secret de signature, et un `secret` envoyé par le
client restait dans le JSON — `NotificationSecrets` ne parcourait que `on_start`, `on_success` et `on_failure`. Il
couvre désormais les quatre listes (`NotificationSecretsTest`).

**Preuves sur k3d (2026-11-05).** `dev/smoke/orchestration.sh` : `complets` (sorties, condition, `for_each` sous
verrou, capteur `run`, approbation) et `externes` (capteur http, inférence compatible OpenAI, appel http dont le corps
cite `steps.resume.outputs.text | json` et `run.id`, contre un FAUX serveur local joint par une connexion `http` du
projet) verts, les huit autres scénarios aussi ; la suite MCP en direct passe 17/17. Rien n'a encore appelé un vrai
OpenMetadata, l'Agentic Platform, un agent A2A ni un vrai serveur d'inférence.
Rejoué le même jour après les décisions du 2026-11-05 (image de 9da5aeaf1 : plafond 16, cron sans cible refusé,
`ScheduleTarget`) : `cron` vert en 291 s (2 runs, graal-api coupé, 3 échéances rattrapées, noms uniques), `complets`
vert en 33 s ; RBAC Kubernetes identique avant et après.

### 6. Versions et quatre yeux (2026-11-04)

- **Révisions** : chaque création et chaque modification qui change la définition écrit une révision
  (`s_system.workflow_revision`, numéro croissant, auteur, définition complète). `GET /workflows/{id}/revisions` les liste
  (les plus récentes d'abord, sans la définition), `GET /workflows/{id}/revisions/{n}` en rend une avec sa définition ;
  restaurer, c'est enregistrer cette définition (une nouvelle révision). Même droit que lire le workflow.
- **`forbid_self_approval`** sur une étape `approval` : le lanceur du run ne peut pas la décider (403).

### 7. Retrait du fournisseur `agentic_platform` de l'étape `agent` (2026-11-12, livrables G1 et G8)

**Pourquoi.** Décision de Vincent du 12/11 (proposition « L'offre graal : deux produits, un éditeur », §2, critère
d'indépendance IND-4) : les deux produits ne se parlent que par des protocoles publics — MCP, A2A, OIDC, webhooks
signés ([ADR 0082](0082-deux-produits-open-source.md) §2). Le fournisseur `agentic_platform`, ajouté le 2026-11-04,
appelait l'API REST **privée** de l'Agentic Platform (`POST /projects/{p}/work-items`, puis `GET /work-items/{id}` et ses
champs `state_outcome`, `workflow_status`, `pending_request`) : un contrat importé d'un produit tiers, que ce produit
change à chaque version mineure ; un jeton de **personne** à portée totale dans la connexion (un compte machine ne peut
pas le fournir) ; jamais joué contre le produit (§5 ci-dessus : « Rien n'a encore appelé … l'Agentic Platform ») ;
aucun client. Pour faire travailler un agent de l'Agentic Platform depuis un workflow : le fournisseur `a2a`, sous un
compte machine de l'autre produit.

**Ce qui change.**
- `provider` ∈ {`llm`, `a2a`} (`AgentTask.PROVIDERS`), et les sept champs qui n'existaient que pour le fournisseur
  retiré sortent du contrat, du domaine, de la console et du serveur MCP : `agent_project`, `agent_workflow`, `title`,
  `fields`, `labels`, `budget_usd`, `accept_outcomes`.
- **Refus explicite, pas 501.** La règle 2 du dépôt (« une fonction coupée répond 501 `feature_disabled` ») vise une
  *opération* du contrat qui existe et qu'un drapeau ou un port absent éteint : un 501 dit « ça existe, c'est éteint,
  un exploitant peut le rallumer ». Ici aucune opération n'est coupée — créer, modifier, valider, lancer un workflow
  répondent — et la valeur n'existe plus nulle part : rien ne la rallume. Elle est donc refusée comme toute valeur
  inconnue d'un champ fermé d'étape : **400 `WORKFLOW_INVALID`** « étape « x » : provider « … » inconnu (a2a, llm) ».
- **Un workflow écrit avant échoue fermé et nommé**, à chaque porte, jamais aiguillé vers `llm` (l'ancien `default` de
  `AgentStepExecutor.start` le faisait) : il se **relit** (`GET`, les champs retirés sont ignorés à la lecture) ; il est
  refusé à l'**écriture** (création, PATCH, application — `WorkflowDag.checkWritable`), à la **validation**
  (`/workflows/validate`), au **lancement** et au **rejeu** (400, contrôle du graphe AVANT d'écrire le run :
  `WorkflowManager.checkGraph`) ; un run **déjà en cours** finit `failed`, « graphe invalide : … » (`WorkflowEngine`) ;
  et l'exécuteur lui-même lève la même erreur nommée (`AgentStepExecutor.unknownProvider`), dernière ligne.
- **Correction non additive du contrat, la seconde** (après `StreamPage`, 2026-10-30) : une valeur d'énumération et
  sept propriétés d'un schéma de requête retirées. Permise ici parce qu'aucun client ne les envoyait et que les garder
  laisserait dans le contrat de graal celui d'un autre produit ; écrite et figée dans
  `ContractStabilityTest#agentProvidersAreLlmAndA2aOnly`.
- **Gardes (G8).** `docs/check-independance.sh` v2 refuse, hors de `docs/`, les jetons de l'API privée de l'Agentic
  Platform (`/work-items`, `state_outcome`, `workflow_status`, `pending_request`, `agentic_platform`,
  `chg_` suivi d'au moins 20 caractères) en plus de son nom ; rouge sur `52c5f7dd2` (58 lignes, la règle du nom n'en
  voyait aucune), vert après ce retrait (`--rev <révision>` pour le rejouer). `AgentProvidersTest` fige les
  fournisseurs à {`llm`, `a2a`} : constante, constantes de la classe, énumération du contrat, validation.

**Ce qui n'est pas vérifié.** Aucune base de dev ni de prod n'a été relue : un workflow existant qui porterait ce
fournisseur n'est pas recensé (requête dans la description de la PR). Le refus est le même qu'il en existe ou non.

## Conséquences

- Contrat : +2 chemins, +2 opérations, +10 schémas ; tout est additif et `NON_EMPTY`. `Task.timeout_seconds` passe d'un
  maximum de 86 400 à 604 800 (7 jours, réservés aux capteurs et approbations : le serveur refuse au-delà d'un jour pour
  les autres types) — un élargissement de borne, sans effet sur un client existant.
- MCP : +1 lecture, +3 écritures — **133 outils, 93 lecture, 40 écriture dont 7 destructifs, 126 par défaut** :
  `validate_workflow` (lecture), `create_workflow`, `update_workflow` (application par nom : le seul `PUT` du serveur,
  exception écrite à la règle 5 de `web/CLAUDE.md`), `decide_workflow_step` (non destructif, notifié ; sa description
  demande une instruction humaine explicite, et graal-api reste juge : `/run/create`, `approvers`) ;
  `get_workflow_run_steps` rend `outputs` et `progress`, `run_workflow` accepte `parameters`.
- Console : un éditeur de graphe (nœuds, liens multiples, panneau par type, vue JSON, validation en direct) et une
  page de run qui montre les sorties, la progression et les boutons d'approbation.
- Les étapes externes consomment du temps de graal-api (appels détachés sur `boundedElastic`), pas de pod : elles
  ne sont pas facturées comme des runs.

## Ce qui ferait changer d'avis

- Des appels lourds ou nombreux (milliers d'appels HTTP par run) : les exécuter dans un pod `http-runner` du
  namespace des runs (isolation réseau par NetworkPolicy plutôt que par `DestinationPolicy`).
- Un besoin d'adresse épinglée (`DataConnection.address`) pour un appel FAIT PAR graal-api : aujourd'hui seule la
  résolution DNS de graal-api s'applique (l'`address` ne vaut que pour les runs, `hostAliases`).

## Amendement du 2026-11-15 (décision D14, MCP + A2A)

- Côté graal seulement : l'étape `agent` a deux fournisseurs, `llm` et `a2a` (le fournisseur `agentic_platform` est
  retiré, §7). L'étape `approval` reste une validation **data** ; pas d'`approval` graal juste avant une `a2a` qui
  valide déjà (une écriture, une décision, prise dans l'Agentic Platform).
- Ni cron ni backfill n'entrent dans Choregos. Le parcours côté Choregos relève de son ADR 0113.
- Le statut de l'ADR (proposée) n'est pas changé par cet amendement.
