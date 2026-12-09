# 0022 — Le serveur MCP expose cinquante outils, dont quatre destructifs sur option

- **Statut** : acceptée (décision de Vincent du 2026-09-30 : « 50 outils »)
- **Date** : 2026-09-28 (rédaction, branche `feat/mcp-outils`) · 2026-10-02 (report sur `main`)
- **Portée** : `web/apps/mcp/`
- **Remplace** : les points 1 (« le chiffre est 13 ») et 2 (« aucun outil de suppression ») de
  l'[ADR 0012](0012-treize-outils-mcp.md). Ses points 3 à 5 (tenant hors des arguments, erreurs du
  contrat telles quelles, notification de chaque écriture) restent en vigueur.
- **Amendée par** l'[ADR 0033](0033-catalogue-mcp-gabarits-espaces-social.md) (proposée, 2026-10-06) :
  58 outils (gabarits low-code, `query_sql`, `start_workspace` / `stop_workspace` non destructifs, volet social),
  puis par l'[ADR 0081](0081-catalogue-mcp-113-outils.md) (proposée, 2026-10-16) : 113 outils, 106 par défaut.
- **Tient compte de** l'[ADR 0026](0026-retrait-de-l-outil-search.md) : `search` reste retiré, et
  ses conditions de retour sont inchangées.

## Contexte

Les outils de l'ADR 0012 (12 depuis l'ADR 0026) couvrent l'acte 7 de la démo (créer, lancer,
planifier un job) et rien d'autre. Un agent qui pilote la plateforme ne peut ni relancer un run en
échec, ni lire un fichier, ni voir un workflow, un espace de travail, une expérience ML, un quota ou
un entrepôt de données. Vincent a demandé le 2026-09-28 un catalogue « beaucoup plus » large, avec
des outils destructifs (arrêt, suppression) annotés comme tels, et a fixé le chiffre à **50** le
2026-09-30.

La branche `feat/mcp-outils` (2026-09-28) portait 50 outils, dont `search` et `get_metrics`. Au
report sur `main` (2026-10-02), deux ne tenaient plus :

1. **`search`** : retiré par l'ADR 0026 (`GET /search` répond 501, et son backend enrichit les
   résultats sans RBAC par objet).
2. **`get_metrics`** : ses trois opérations (`getMetricsForRun`, `getMetricsForJob`,
   `getMetricsForProject`) ont un routeur, donc ne figurent pas dans
   `backend/app/src/test/resources/contract/operations-sans-routeur.txt`, mais répondent
   **toujours 501 `feature_disabled: metrics`** : le port `MetricRepositoryAdapter` n'a aucun
   adaptateur (VictoriaMetrics retiré au S0), seul le bouchon de
   `backend/app/…/app/disabled/DisabledAdapters.java` existe. Un outil qui répond toujours 501 est
   retiré, pas masqué (même raisonnement que l'ADR 0026 §3).

## Décision

### 1. Cinquante outils : 37 en lecture, 13 en écriture dont 4 destructifs

Par domaine : projets, jobs et runs (liste, relance, arrêt, journaux, événements, fichiers
produits), workflows, buckets et fichiers (lecture et dépôt), catalogue (métadonnées, description
d'une table), entrepôts de données, low-code (vérification et génération de code, proxifiées vers
le moteur), espaces de travail (liste, démarrage, arrêt), expériences et modèles ML, bibliothèques,
secrets (**noms seulement**), infrastructures, runtimes et types d'instance, quotas, usages et coûts,
activité (connexions, notifications, journal des actions). La liste fait foi dans
`web/apps/mcp/src/tools/` ; le README la reprend opération par opération, avec les opérations
écartées et la raison.

Les deux places libérées sont prises par des outils adossés à des opérations **servies** :

| Retiré        | Remplacé par         | Opération(s)                                                                                                         | Pourquoi celui-là                                                                                                                       |
| ------------- | -------------------- | -------------------------------------------------------------------------------------------------------------------- | --------------------------------------------------------------------------------------------------------------------------------------- |
| `search`      | `list_audit_actions` | `GET /audit/actions` (`findAuditActions`, R2.4)                                                                      | Le journal des actions, humaines ou d'agent, sous RBAC (`/audit/read`) : ce qu'un superviseur demande à un agent. Pas d'adresse IP en sortie |
| `get_metrics` | `get_experiment`     | `GET /projects/{projectId}/experiments/{experimentId}` (`findExperimentById`) · `…/metrics` (`getExperimentById`)   | Les métriques qui **existent** : celles des runs d'une expérience ML, en base (R2DBC)                                                   |

Les 12 outils d'origine gardent nom, ordre et comportement. `test/contract.test.ts` fige les
comptes (`READ_TOOL_COUNT` 37, `WRITE_TOOL_COUNT` 13, `DESTRUCTIVE_TOOL_COUNT` 4, `TOOL_COUNT` 50,
`DEFAULT_TOOL_COUNT` 46).

### 2. Rien de destructif par défaut

Les quatre outils qui arrêtent ou suppriment — `cancel_run`, `cancel_workflow_run`,
`delete_workspace`, `delete_bucket_file` — sont marqués `destructive`, annoncés
`destructiveHint: true` / `idempotentHint: true`, et **enregistrés seulement si l'exploitant pose
`GRAAL_MCP_ALLOW_DESTRUCTIVE=1`**. Un serveur par défaut expose donc 46 outils, et l'argument RSSI
de l'ADR 0012 tient toujours dans cette configuration : on peut retirer son rôle à un agent, et
entre-temps il ne détruit rien.

Quand l'option est posée, ces outils passent par la même chaîne que toute écriture : garde de projet
avant le réseau, `owner` d'un jeton machine, notification « Agent », ligne `CLIENT` au journal
d'audit des actions (`test/audit.test.ts` couvre les 13 écritures). `DELETE` n'est appelé que par
un outil destructif (test). Aucun outil ne supprime un projet, un job, un workflow, un secret, une
table ni une bibliothèque : ces gestes restent humains.

Arrêter un espace de travail, c'est le supprimer : le backend n'a pas de pause
(`WorkspaceManager.updateWorkspace` n'écrit que la ligne). L'outil le dit dans sa description.
`create_workspace` n'accepte que `jupyter` et `vscode`, les seuls types dont l'image est épinglée
par la plateforme (`RuntimeImageResolver.MANAGED_WORKSPACES`) ; les autres tirent une image
`docker.io` (dette C13 du backend).

### 3. Aucune valeur de secret ne sort

`list_secrets` rend des noms ; l'opération qui rend une valeur (`findSecretById`,
`findSecretDataById`) n'est adossée à aucun outil (test). Toute sortie, succès comme erreur, passe
par `src/api/redact.ts`, qui remplace par `[redacted]` les valeurs rangées sous un nom de secret du
contrat (`password`, `secret_key`, `access_key`, `kubeconfig`, `token`…).

### 4. Seules les opérations servies

Aucun outil ne s'adosse à une opération de la liste sans routeur (test, contre
`backend/app/src/test/resources/contract/operations-sans-routeur.txt`, copie dans
`test/fixtures/` pour les clones sparse) **ni à une opération dont le port n'a pas d'adaptateur**
(`DisabledAdapters` : métriques, recherche — vérifié à la main au 2026-10-02, pas encore par un
test). Un 501 reste une réponse légitime, rendue `feature_disabled`, quand il dépend de la
configuration (image de runtime non posée, moteur low-code absent).

## Conséquences

- Le site et le discours disent **50 outils, 46 par défaut**, et « aucun outil destructif sans
  décision de l'exploitant » — plus « aucun outil de suppression, par construction ».
- La suite live ne couvre que les 12 d'origine (`test/live-tools.ts`) : les 38 autres ne sont
  éprouvés que contre le faux. C'est écrit dans le README, § Ce qui n'est pas vérifié, et dans le
  registre des écarts (F8.1).
- L'argumentaire de l'acte 7 (« il ne peut rien détruire ») vaut pour la configuration par défaut ;
  une démo qui pose `GRAAL_MCP_ALLOW_DESTRUCTIVE=1` doit le dire.
- `list_audit_actions` exige `/audit/read` (ou `/tenant/admin`) : un agent sans ce rôle reçoit le
  refus du contrat, rendu tel quel. C'est le RBAC, pas une panne.

## Ce qui ferait changer d'avis

- Un agent qui supprime à tort sur une installation où l'option est posée : on retire l'option, pas
  l'annotation.
- Le backend expose un vrai arrêt/démarrage d'espace de travail : `create_workspace` /
  `delete_workspace` laissent la place à `start_workspace` / `stop_workspace`, non destructif.
- Un adaptateur de métriques revient (`MetricRepositoryAdapter` réel) : `get_metrics` peut revenir,
  par une fiche qui amende celle-ci et ajuste le compte.
- `search` satisfait les conditions de l'ADR 0026 : idem.

## Voir aussi

[ADR 0012](0012-treize-outils-mcp.md) · [ADR 0026](0026-retrait-de-l-outil-search.md) ·
[`web/apps/mcp/README.md`](../../web/apps/mcp/README.md) ·
[ADR 0009](0009-lowcode-service-sans-etat.md) (le moteur low-code, sans état)
