# 0012 — Le serveur MCP expose treize outils, et aucun ne supprime

- **Statut** : acceptée — **points 1 et 2 remplacés** par l'[ADR 0022](0022-catalogue-mcp-etendu.md) (50 outils, 4 destructifs sur option)
- **Date** : 2026-09-25
- **Portée** : `web/apps/mcp/`
- **Amendée par** [0026](0026-retrait-de-l-outil-search.md) (2026-09-29) : **12 outils** — `search` retiré, 8 en lecture, 4 en écriture

## Contexte

Le positionnement de graal est « plateforme data & IA souveraine, **pilotable par vos agents IA** ».
Le plan de relance en fait une obligation (P9 : « obligatoire, pas optionnel ») et l'acte 7 de la
démo le met en scène : un agent crée un job, le lance, le planifie, devant un public.

Le plan annonce **« 12 outils »** puis en énumère **13** :

- lecture (9) : `list_projects`, `search`, `list_jobs`, `get_job`, `get_run`, `get_run_logs`,
  `list_catalog`, `list_bucket_files`, `get_costs` ;
- écriture (4) : `upload_code`, `create_job`, `run_job`, `schedule_job`.

L'écart bloque deux chantiers : le site refuse d'annoncer un total, et le scénario de démo inscrit
le sujet dans ses préalables (« trancher avant J7 et ne citer le chiffre que s'il est juste »).
C'est aussi l'arbitrage n° 3 du périmètre v1.

Contrainte de méthode : **`graal-api` n'a jamais démarré** et ne démarrera pas avant le S2/S3.
Le seul socle vérifiable est le contrat `backend/protocol/src/main/resources/merged.yaml`
(198 chemins, 342 opérations).

## Décision

### 1. Le chiffre est **13**

C'est l'annonce « 12 » qui est fausse, pas la liste. Les 13 outils sont livrés, et chacun s'adosse
à une opération **réelle** du contrat, vérifiée :

| # | Outil | Opération(s) | Entrée du périmètre v1 |
|---|---|---|---|
| 1 | `list_projects` | `GET /projects` (`findProjects`) | Projets — garder |
| 2 | `search` | `GET /search` (`search`) | Recherche (passe en Postgres) |
| 3 | `list_jobs` | `GET /projects/{projectId}/jobs` (`findJobsByProjectId`) · `GET /jobs` (`findJobs`) | Jobs — garder |
| 4 | `get_job` | `GET /jobs/{jobId}` (`findJobByJobId`) | Jobs — garder |
| 5 | `get_run` | `GET /jobs/{jobId}/runs/{runId}` (`findRunByJobIdAndRunId`) · `GET /jobs/{jobId}/runs` (`findRunsByJobId`) | Runs — garder |
| 6 | `get_run_logs` | `GET /jobs/{jobId}/runs/{runId}/logs` (`getLogs`) | Logs — garder |
| 7 | `list_catalog` | `findLayers` · `findDatabases` · `findTables1` · `findFields` | Catalogue — garder |
| 8 | `list_bucket_files` | `findBuckets` · `getDataFiles` | Buckets — garder |
| 9 | `get_costs` | `GET /costs` (`getCosts`) | Usage et coûts — garder |
| 10 | `upload_code` | `POST /libraries` (`uploadLibrary`) | Librairies — garder |
| 11 | `create_job` | `POST /projects/{projectId}/jobs` (`createJobForProject`) | Jobs — garder |
| 12 | `run_job` | `POST /jobs/{jobId}/runs` (`createRunForJob`) | Runs — garder |
| 13 | `schedule_job` | `GET /jobs/{jobId}` puis `PATCH /jobs/{jobId}` (`updateJob`) | Workflows et cron — garder |

Aucun outil ne repose sur une fonction masquée ou supprimée par le périmètre v1. Deux points
méritaient d'être tranchés :

- **`upload_code` → `POST /libraries`**, et non un dépôt dans un bucket. C'est le chemin réel du
  code d'un job : l'opération rend une `BlobMetadata` dont la `key` se référence en `FileLibrary`,
  et le scheduler Kubernetes du legacy fait `aws s3 cp s3://libraries/<key>` pour l'installer dans
  le pod. Déposer le fichier dans un bucket quelconque aurait produit une clé que rien n'exécute.
- **`schedule_job` → `PATCH /jobs/{jobId}` en JSON Patch RFC 6902**, pas une opération dédiée :
  il n'en existe pas, la planification est un champ du `Job` (`schedule`, discriminé `cron`/`once`).

**Aucun outil n'a été ajouté** au-delà des 13 nommés — pas même un `whoami`, qui aurait été
commode mais aurait rouvert la question du chiffre le jour où quelqu'un le compte à l'oral.

### 2. Aucun outil de suppression

Jamais. C'est une décision du plan, et c'est l'argument qui rend acceptable de laisser un agent
agir sur une plateforme de production : on peut lui retirer son rôle, et entre-temps il ne peut
rien détruire. La règle est **exécutable**, pas seulement écrite : un test refuse toute opération
`DELETE` et tout nom d'outil en `delete_*`, et l'annotation MCP `destructiveHint` vaut `false`
sur les 13.

### 3. Le tenant n'est jamais un argument d'outil

Il vient des identifiants de la session, et il est figé à l'ouverture. Deux modes :

- **jeton présenté** — l'appelant envoie `Authorization: Bearer <jeton d'agent>` (c'est ce que
  propose déjà l'écran « Connecter un agent » de la console) ; le tenant est déduit du **realm**
  porté par le jeton ;
- **Application graal** — le serveur détient les `client_credentials` d'une Application par tenant
  (mode décrit par P9), et le tenant est choisi par l'en-tête `X-Graal-Tenant`.

Le second mode donne les droits de l'agent à quiconque atteint le port : il est donc **refusé hors
loopback** sans `GRAAL_MCP_REQUIRE_BEARER=1`. Dans les deux cas, un jeton dont l'`iss` ne désigne
pas le realm du tenant est rejeté **avant** tout appel à l'API.

### 4. Les erreurs du contrat remontent telles quelles

Un `501 feature_disabled` est une réponse légitime — une fonction coupée par le périmètre v1, pas
une panne. L'outil rend `{"kind": "feature_disabled", "status": 501, …}` avec le message du
contrat et l'indice « ne pas réessayer ». Les valeurs par défaut du serveur ne s'appliquent que
lorsque le corps du contrat est muet.

### 5. Chaque écriture pousse une notification

`POST /notifications` (`sendNotification`), acteur `agent-mcp`. C'est ce qui allume le badge
« Agent » pendant l'acte 7, donc ce qui rend la gouvernance visible. Une notification en échec ne
fait **pas** échouer l'action : le résultat porte `notified: false` et la raison.

## Conséquences

- Le site et le discours commercial peuvent écrire **13 outils**, 9 lecture / 4 écriture.
- `docs/plan-relance.md` §7 et P9 disent encore « 12 » : à corriger par le propriétaire du plan.
  L'arbitrage n° 3 de `docs/strategie/perimetre-v1.md` est tranché par cette fiche.
- Un outil ne peut plus être ajouté sans une opération du contrat derrière lui : le test le refuse.
- `schedule_job` dépend d'un `PATCH` que le backend doit implémenter sur le champ `schedule` ;
  si le portage choisit une autre voie, cette fiche change.
- Le provisionnement Keycloak doit créer un **client d'Application par tenant**. Le contrat du
  realm (`dev/keycloak/README.md` §5) ne le prévoit pas encore : c'est un manque à combler avant
  la démo, et il n'appartient pas à ce paquet.

## Ce qui ferait changer d'avis

- Le vrai `graal-api` répond autrement que le contrat (formes de page, media types, codes) : les
  outils changent, le **compte** ne change pas.
- Le backend expose une opération de planification dédiée : `schedule_job` la prend, la liste ne
  bouge pas.
- Quelqu'un décide qu'un agent doit pouvoir supprimer : il faudra rouvrir cette fiche **et** le
  plan, et refaire l'argumentaire RSSI de l'acte 7. Ce n'est pas un réglage.

## Voir aussi

[`web/apps/mcp/README.md`](../../web/apps/mcp/README.md) ·
`docs/strategie/scenario-demo-v0.md` (acte 7) ·
`docs/strategie/perimetre-v1.md` (arbitrage n° 3) ·
[`dev/keycloak/README.md`](../../dev/keycloak/README.md)
