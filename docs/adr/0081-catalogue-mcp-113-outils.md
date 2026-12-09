# ADR 0081 — Le serveur MCP compte 123 outils, dont 116 enregistrés par défaut (113 et 106 jusqu'au 2026-10-19)

**Date** : 2026-10-16, amendée le 2026-10-19 (catalogue de gouvernance, §4) · **Statut** : acceptée le 2026-10-27 (Vincent, sur recommandation de l'orchestrateur ; compte vérifié dans le code ce jour : `TOOL_COUNT` 127, 90 lecture, 37 écriture dont 7 destructifs, 120 par défaut) · **Portée** : `web/apps/mcp/` · **Amende** :
l'[ADR 0033](0033-catalogue-mcp-gabarits-espaces-social.md) §1 (le compte : 58) et, par elle, l'[ADR 0022](0022-catalogue-mcp-etendu.md) §1

## Contexte

L'ADR 0033 fixe le catalogue à 58 outils (2026-10-06). Les lots du programme « graal complet »,
fusionnés ensemble le 2026-10-14 (`integ/complet`, puis #106 sur `main`), en ont ajouté 55. Chaque
lot a sa décision (ADR 0043, 0049, 0053, 0063, 0042 §6, 0036, 0080 §7, registre des écarts F8.8,
F8.10, F8.12), sauf le **lot L07** (connecteurs et données), dont les onze outils n'avaient aucune
ADR : `docs/adr/` était hors de son périmètre. Le code dit 113, `test/contract.test.ts` le vérifie ;
les ADR disaient encore 58.

## Décision

### 1. Le compte

|                                       | Lecture | Écriture | dont destructifs | Total   | Par défaut |
| ------------------------------------- | ------- | -------- | ---------------- | ------- | ---------- |
| ADR 0033 (2026-10-06)                 | 41      | 17       | 4                | 58      | 54         |
| `main` au 2026-10-16                  | 82      | 31       | 7                | **113** | **106**    |
| `feat/catalogue-mcp` (2026-10-19, §4) | 87      | 36       | 7                | 123     | 116        |
| avec `main` (2026-10-22)              | 90      | 37       | 7                | **127** | **120**    |

Les valeurs font foi dans `web/apps/mcp/src/tools/index.ts` (`READ_TOOL_COUNT`, `WRITE_TOOL_COUNT`,
`DESTRUCTIVE_TOOL_COUNT`, `TOOL_COUNT`, `DEFAULT_TOOL_COUNT`) ; la liste opération par opération sort
de `pnpm -C web/apps/mcp tools`. Les 7 destructifs (`cancel_run`, `cancel_workflow_run`,
`delete_bucket_file`, `delete_workspace`, `delete_session`, `cancel_backfill`, `delete_trigger`) ne
sont enregistrés qu'avec `GRAAL_MCP_ALLOW_DESTRUCTIVE=1`, comme le veut l'ADR 0022.

### 2. Le lot L07 (connecteurs et données) : onze outils

- **Lectures (9)** : `list_connections`, `test_connection`, `inspect_connection` (leurs `POST`
  n'écrivent rien — **`test_connection` est une écriture depuis le 2026-11-26**, voir l'historique), `search_catalog`, `list_lineage_datasets`, `get_lineage`, `get_run_lineage`
  (URI masquées), `get_run_quality`, `get_preview`.
- **Écritures (2)** : `create_connection` — n'accepte qu'un `secret_id`, **jamais la valeur d'un
  secret** (règle 11 du README du serveur) ; `preview_lowcode_step` — lance un run éphémère, donc
  compté en écriture.
- **Aucun destructif** : supprimer une connexion reste un geste de la console.

### 2 bis. Mise à jour du 2026-10-21 : `get_run_report` (114 outils)

Une lecture de plus, `get_run_report` (`GET /jobs/{jobId}/runs/{runId}/report`, `getRunReport`) : le
rapport d'exécution qu'un run DÉCLARE, quel que soit son outil ([ADR 0083](0083-exploiter-un-pipeline-client-dans-graal-run.md)
§4, lot L4). **114 outils, 83 en lecture, 31 en écriture, 7 destructifs, 107 par défaut.** Aucun
outil propre à dbt : le format est celui de la plateforme.

### 3. Ce qui ne change pas

Les points 3 à 5 de l'ADR 0012 (locataire hors des arguments, erreurs du contrat telles quelles,
notification de chaque écriture), la règle « aucune valeur de secret ne sort » de l'ADR 0022, et la
frontière de l'ADR 0080 : décider d'une validation, administrer une politique, révoquer, créer une
clé ou un budget, payer restent des gestes humains, sans outil.

### 4. Amendement du 2026-10-19 : le catalogue de gouvernance, dix outils

La couche de gouvernance du catalogue (contrat `929e8437`, branche `feat/catalogue-backend`) est
exposée aux agents par `web/apps/mcp/src/tools/catalog.ts` (branche `feat/catalogue-mcp`, commits
`216a4f89` et `3f4097e9`). Le compte passe de 113 à **123**, de 106 à **116** par défaut ; aucun
destructif de plus (7).

- **Lectures (+5)** : `preview_table` (aperçu des lignes, sous les droits de l'appelant),
  `get_table_statistics`, `get_table_history` (snapshots Iceberg), `list_glossary_terms`,
  `get_glossary_term`.
- **Écritures (+5)** : `set_table_owner`, `set_table_tags`, `set_column_classification`,
  `certify_table`, `synchronize_catalog`. Elles suivent `set_table_description` : lecture avant
  patch, JSON Patch (RFC 6902), refus « rien à changer » sans écriture, notification « Agent », et la
  politique de l'agent (ADR 0080 §6) s'applique comme à toute écriture.
- **Enrichis, sans changer de nom** : `search_catalog` (recherche à facettes : couche, format, tag,
  propriétaire, certification, qualité, classification, colonne) et `get_table` (`qualified_name`
  prêt pour `query_sql`, propriétaire, tags, certification, termes de glossaire, état).
- **Masquage** : les URI à identifiants et les propriétés de table portant un secret (clés,
  jetons, signatures) sont masquées avant de sortir (revue de sécurité, `3f4097e9`).
- **Chemin d'un agent** : `search_catalog` → `get_table` → `preview_table` → `query_sql` avec le
  `qualified_name`.

Mesuré le 2026-10-19 : `pnpm -C web/apps/mcp tools` sur `feat/catalogue-mcp` rend 123 outils (87
lecture, 29 écriture, 7 destructifs) ; sur `origin/main` (`5384c8e4`), 113 noms (82 lecture, 24
écriture, 7 destructifs). Les dix noms ajoutés sont exactement ceux ci-dessus (comparaison des listes de
noms des deux arbres). Les valeurs font foi dans `READ_TOOL_COUNT` (87), `WRITE_TOOL_COUNT` (36,
destructifs compris) et `DEFAULT_TOOL_COUNT` (116) de la branche ; `contract.test.ts` les vérifie. Ce
paragraphe vaut à la fusion de `feat/catalogue-mcp`. Le nom du fichier de cette ADR garde « 113 » pour
ne pas casser les liens existants.

## Conséquences

- Le site et la démo citent **116 outils par défaut** (123 avec les destructifs) à la fusion de
  `feat/catalogue-mcp`. Avant : 106 par défaut (vérifié sur dev le 2026-10-16 : `tools/list`
  rend 106) ; 113 avec les destructifs.
- Changer le nombre d'outils sans amender ce compte fait échouer `contract.test.ts` : la prochaine
  évolution du catalogue écrit une ADR qui amende celle-ci.

## Ce qui ferait changer d'avis

Un client qui demande un catalogue réduit (profil « lecture seule », ou par domaine) : ce serait une
option d'enregistrement, comme `GRAAL_MCP_ALLOW_DESTRUCTIVE`, pas une baisse du compte.

## Amendements

### 2026-10-19 — `set_job_notifications` : 114 outils, 107 par défaut

**Contexte.** Le chantier P2 « alertes produit » rend les alertes d'un job exploitables : webhooks
signés (`X-Graal-Signature: t=<epoch>,v1=<hex HMAC-SHA256(secret, t.corps)>`), repris sur 5xx et délai
dépassé, historique d'envoi, éditeur dans la console. Sans outil, un agent qui crée un job (`create_job`)
et le planifie (`schedule_job`) ne peut pas dire qui prévenir quand il échoue — la boucle
« construire, planifier, surveiller » s'arrête à la console.

**Décision.** Un outil d'**écriture**, non destructif : `set_job_notifications` remplace les alertes d'un
job (`GET /jobs/{jobId}` puis `PATCH /jobs/{jobId}` en `add /notifications`, opération `updateJob` du
contrat existant ; aucune opération nouvelle n'est appelée).

|                          | Lecture | Écriture | dont destructifs | Total   | Par défaut |
| ------------------------ | ------- | -------- | ---------------- | ------- | ---------- |
| ADR 0081 (2026-10-16)    | 82      | 31       | 7                | 113     | 106        |
| Amendement du 2026-10-19 | 82      | **32**   | 7                | **114** | **107**    |

**Justification, point par point.**

- _Pourquoi un outil et pas une option de `create_job`_ : les alertes changent après la création (un
  destinataire part, un canal change) ; un outil qui remplace la liste entière est idempotent dans son
  intention et se relit par `get_job`.
- _Pourquoi il perce le filet anti-secrets_ : un webhook nouveau reçoit un secret de signature que
  l'API ne rend **qu'une fois**, dans la réponse de l'écriture. Le masquer le perdrait, et l'alerte
  serait signée d'un secret que personne n'a. Il devient donc le **second** outil `revealsSecret`,
  après `create_trigger`, pour la même raison et sous les mêmes règles : valeur enveloppée
  (`RevealedSecret`), une seule occurrence dans la sortie, jamais dans la notification « Agent », jamais
  pour un webhook gardé par son `id`. `test/contract.test.ts` fige la liste à ces deux outils.
- _Ce qu'il ne fait pas_ : il ne lit ni n'écrit une chaîne de connexion Event Hub (clé) — les alertes
  Event Hub en place sont gardées telles quelles ; il ne propose pas le type `ai` (l'API répond 501
  `feature_disabled`) ; il ne montre jamais les en-têtes d'un webhook (souvent un jeton du
  destinataire), qu'il conserve pour un webhook désigné par son `id`.
- _Pourquoi pas une ADR nouvelle_ : le compte est celui de cette ADR, et le changement n'ajoute aucune
  règle de conception ; l'exception au filet suit le précédent de `create_trigger` (ADR 0049).

**Conséquences.** `READ_TOOL_COUNT` 82, `WRITE_TOOL_COUNT` 32, `DESTRUCTIVE_TOOL_COUNT` 7,
`TOOL_COUNT` 114, `DEFAULT_TOOL_COUNT` 107 (`test/contract.test.ts`, `test/tools.test.ts`,
`test/audit.test.ts`). Le site (`/ai-agents`, `docs/mcp`) cite 114 outils, 107 par défaut. Le titre et
le nom de fichier de cette ADR gardent « 113 » : les liens entrants ne cassent pas.

## Historique

| Date       | Changement                                                                                                                                                                                                                                                                                                                                                                                                                                                 |
| ---------- | ---------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| 2026-10-19 | **+2 lectures (cumul avec l'amendement ci-dessus et `get_run_report` : 117 outils, 85 lecture, 32 écriture dont 7 destructifs, 110 par défaut)** : `list_devices` et `get_device`, deux lectures des devices edge (lot E5 de l'[ADR 0085](0085-edge-evenementiel-mqtt.md)), sans clé, certificat, kubeconfig ni code d'enrôlement ; `run_job` accepte `device_id`. L'enrôlement reste humain (ADR 0027 M12) : aucun outil ne l'expose (`contract.test.ts`) |
| 2026-10-22 | **Cumul à l'intégration (`integ/2026-10-22`) : 127 outils, 90 lecture, 37 écriture dont 7 destructifs, 120 par défaut** : les +10 du catalogue de gouvernance (§4, 123 / 116 sur la base de 113) s'ajoutent aux +4 déjà notés (`set_job_notifications`, `get_run_report`, `list_devices`, `get_device`). `test/contract.test.ts` porte ces valeurs.                                                                                                        |
| 2026-10-27 | **+2 lectures : 129 outils, 92 lecture, 37 écriture dont 7 destructifs, 122 par défaut** : `get_secret_store` et `check_secret_store`, le coffre des secrets du locataire ([ADR 0095](0095-coffre-des-secrets-du-locataire-enfichable.md)) — l'état et la vérification, jamais un identifiant ; aucun outil ne configure le coffre (les identifiants ne passent jamais par un agent). Branche `feat/coffre-externe-locataire` |
| 2026-11-03 | **+1 lecture, +3 écritures : 133 outils, 93 lecture, 40 écriture dont 7 destructifs, 126 par défaut** : `validate_workflow` (lecture, aucune écriture), `create_workflow`, `update_workflow` (application par nom, `PUT …/apply/workflows/{name}` — seul `PUT` du serveur, garde de `contract.test.ts`), `decide_workflow_step` (approbation ou rejet, non destructif, notifié) ; `get_workflow_run_steps` rend `outputs` et `progress`, `run_workflow` accepte `parameters` ([ADR 0102](0102-workflows-complets-etapes-externes-sorties-eventail.md)). |
| 2026-11-04 | **+1 lecture : 134 outils, 94 lecture, 40 écriture dont 7 destructifs, 127 par défaut** : `get_workflow_revisions` (la liste des révisions d'un workflow, ou une révision et sa définition bornée) ; l'étape `approval` accepte `forbid_self_approval` ([ADR 0102](0102-workflows-complets-etapes-externes-sorties-eventail.md) §6). |
| 2026-11-25 | **+2 lectures : 146 outils, 101 lecture, 45 écriture dont 7 destructifs, 139 par défaut** (sur 144 / 137 : `import_oozie`, ADR 0105 H5 ; `kerberos_kdc_status`, `kerberos_client_config`, ADR 0114 KG2e ; les sept outils des magasins gérés, ADR 0120 lot 5 — comptes non notés ici jusque-là) : `list_kerberos_realms` et `list_kerberos_identities` ([ADR 0114](0114-kerberos-le-kdc-du-client-ou-un-kdc-gere-par-client.md), lot K2) ; `create_connection` accepte `kerberos_identity_id`. Déclarer, modifier ou supprimer un realm ou une identité restent humains (`contract.test.ts`) ; une identité ne rend jamais où vit sa clé. |
| 2026-11-26 | **Reclassement : 146 outils, 100 lecture, 46 écriture dont 7 destructifs, 139 par défaut** (total et défaut inchangés) : `test_connection` passe de la lecture à l'écriture. Le test d'une connexion kerbérisée ([ADR 0114](0114-kerberos-le-kdc-du-client-ou-un-kdc-gere-par-client.md) K4, identité K2) ou d'une connexion `http` que l'exploitant envoie en run ([ADR 0071](0071-connexions-de-donnees-d-un-projet.md)) **lance un run de test** du projet : quota consommé, pod sur une infrastructure, 10 à 60 s. L'outil s'annonce `readOnlyHint: false` avec une description qui le dit, notifie, accepte `approval_id` (ADR 0080 §6), transmet `infrastructure_id`, et sort du profil `read` ; il n'est pas destructif (le run de test s'arrête une fois le résultat lu). `contract.test.ts`, `tools.test.ts`, `audit.test.ts`, `profile-read.test.ts` |
