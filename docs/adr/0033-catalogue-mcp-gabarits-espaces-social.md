# ADR 0033 — Le serveur MCP passe à 58 outils : gabarits low-code, arrêt réversible des espaces, volet social

**Date** : 2026-10-06 · **Statut** : acceptée le 2026-10-27 (Vincent, sur recommandation de l'orchestrateur ; son compte de 58 outils est amendé par l'ADR 0081) · **Portée** : `web/apps/mcp/` · **Amende** : l'[ADR 0022](0022-catalogue-mcp-etendu.md)
§1 (le compte) et « Ce qui ferait changer d'avis », point 2 (start/stop d'un espace) · **Amendée par** : l'[ADR 0081](0081-catalogue-mcp-113-outils.md) (2026-10-16 : 113 outils, 106 par défaut)

## Contexte

Trois fonctions du backend sortent du repli 501 le 2026-10-06 :

1. la **galerie de gabarits low-code** et les **actions du moteur** (`findTemplates`,
   `findTemplateVersions`, `findTemplateMetadata`, `GenerateTemplate`, `applyTask` — #54) ;
2. **démarrer et arrêter un espace de travail** (`startWorkspace`, `stopWorkspace` — dette 58 du
   backend) : l'arrêt met l'espace à zéro réplique et **garde ses fichiers** ;
3. le **volet social** : timeline, commentaires, abonnements (39 opérations — #52).

L'ADR 0022 prévoyait le deuxième cas : « Le backend expose un vrai arrêt/démarrage d'espace de
travail : […] `start_workspace` / `stop_workspace`, non destructif ».

## Décision

### 1. Huit outils de plus : 58 (41 en lecture, 17 en écriture dont 4 destructifs)

| Outil | Nature | Opération(s) | Droit côté graal-api |
|---|---|---|---|
| `list_templates` | lecture | `GET /templates`, `/templates/{name}/versions`, `/templates/{name}/versions/{version}` | `/lowcode/read` (locataire) |
| `render_template` | lecture (POST sans état) | `GET /templates/{name}/versions` si la version est omise, `POST /renders/{name}/versions/{version}` | `/lowcode/execute` |
| `verify_dag` | lecture (POST sans état) | `POST /tasks/actions` (`type: verify`) | `/lowcode/execute` |
| `start_workspace` | écriture | `GET /workspaces/{id}` (garde de projet), `POST /workspaces/{id}/start` | `/workspace/edit` ou `/project/edit` |
| `stop_workspace` | écriture, **non destructive** | `GET /workspaces/{id}`, `POST /workspaces/{id}/stop` | idem |
| `comment_activity` | écriture | `POST /activities/{activity_id}/comments` | lecture de la cible de l'activité |
| `follow_resource` | écriture | `POST /<type>s/{<type>_id}/followers`, 9 types | lecture de la ressource |
| `query_sql` (ajouté le 2026-10-06, ADR 0020 §5) | lecture (POST sans état) | `POST /datawarehouses/{datawarehouseId}/queries`, `GET /datawarehouses` si l'entrepôt est omis (celui de type `trino`) | `/datawarehouse/read` |

`query_sql` refuse **avant le réseau** toute instruction qui ne commence pas par SELECT, WITH, SHOW,
DESCRIBE ou EXPLAIN (EXPLAIN ANALYZE compris, qui exécute) et tout `;` entre deux instructions ;
graal-api refait le contrôle (`ReadOnlySqlClassifier`) et refuse toute table hors de l'entrepôt. Sa
sortie est taillée pour un modèle : 50 lignes par défaut (1000 au plus, plafond du serveur), cellules
de texte coupées à 1000 caractères, types des colonnes. Les refus et les échecs ont leur `kind`
(`query_refused`, `query_failed`).

Et `list_activity` gagne `kind: "project"` : la timeline d'un projet
(`GET /activities?resource_type=project`, curseur `X-Cursor`), sous la garde de projet. Le nom
`list_activity` existait déjà (connexions, notifications) : la timeline y est un troisième fil plutôt
qu'un outil homonyme.

Comme toute écriture, les quatre nouvelles notifient (`actor_kind: agent`, `channel: mcp`) et
laissent une ligne `CLIENT` au journal d'audit des actions (`test/audit.test.ts` couvre les 17).

### 2. `stop_workspace` n'est pas un destructif

Un destructif (ADR 0022 §2) perd quelque chose : un run arrêté ne reprend pas, un fichier supprimé
ne revient pas. Un espace arrêté garde ses fichiers et `start_workspace` le ramène. Il est donc
annoncé `destructiveHint: false`, `idempotentHint: true`, et exposé par défaut. Le garde-fou de
nommage de `test/contract.test.ts` (`stop_*` ⇒ destructif) porte une exception NOMMÉE pour lui seul.
`delete_workspace` reste destructif et sur option.

### 3. `render_template` ne crée pas de graphe

Un graphe de la console range le tracé de l'éditeur (`metadata.flow` : nœuds, positions, paramètres
dans le mini-langage de la console), pas le DAG du moteur. Créer un graphe depuis un DAG obligerait à
recopier dans le serveur MCP le registre des nœuds de l'éditeur ; un graphe sans tracé s'ouvrirait
vide. Le DAG rendu se vérifie (`verify_dag`) puis part dans un job (`create_job`, type `lowcode`).

### 4. Ce qui reste écrit de l'ADR 0012 (dettes 1 et 2 du serveur MCP)

Les opérations appelées en plus de celle que l'outil nomme : `GET /infrastructures` par `run_job`, `rerun_run`,
`schedule_job`, `run_workflow` et `create_workspace` quand l'infrastructure n'est pas donnée, et
`GET /projects/{id}` avant chaque `POST /notifications` (le destinataire est le propriétaire du
projet). Chaque outil les déclare dans ses `operations`, vérifiées contre le contrat par
`test/contract.test.ts`. La variable `GRAAL_MCP_INFRASTRUCTURE_ID` fixe l'infrastructure et évite
cet appel ; toutes les variables d'environnement sont dans le tableau du `README.md` du serveur.

## Conséquences

- Compte : **58 outils, 54 par défaut** (4 destructifs sur option, inchangés). Le site
  (`web/apps/site`, pages `mcp`, `sovereignty`, `security`, composant `AgentFeed`) dit encore 50 et 46 :
  à aligner à la fusion, avec le registre des écarts (F8.1).
- La suite live (`test/live-tools.ts`) ne couvre toujours que les 12 d'origine : les huit nouveaux
  ne sont éprouvés que contre le faux.
- `comment_activity` ne peut pas appliquer la garde de projet du client (`GRAAL_MCP_PROJECT_ID`) : une
  activité ne dit pas son projet sans relire la timeline. La frontière reste le RBAC de graal-api
  (lire la cible de l'activité).

## Ce qui ferait changer d'avis

- Un graphe de la console qui range le DAG du moteur (ou un convertisseur partagé) : `render_template`
  pourra créer le graphe.
- Un espace dont l'arrêt perd des données (stockage éphémère) : `stop_workspace` redevient destructif.

## Voir aussi

[ADR 0022](0022-catalogue-mcp-etendu.md) · [ADR 0009](0009-lowcode-service-sans-etat.md) ·
[ADR 0028](0028-espaces-de-travail-servis-par-graal-api.md) · [`web/apps/mcp/README.md`](../../web/apps/mcp/README.md)
