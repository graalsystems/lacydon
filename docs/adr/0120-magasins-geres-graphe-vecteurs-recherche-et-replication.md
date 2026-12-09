# ADR 0120 — Magasins gérés non SQL (Neo4j, Qdrant, OpenSearch, Milvus) : une ressource `/datastores`, une réplication rendue par graal et bornée par la plateforme, des nœuds low-code par moteur

**Date** : 2026-11-13 · **Statut** : acceptée (Vincent, 2026-11-13 : « en plus des entrepôts sql, je veux supporter
d'autres technologies de stockage : neo4j, milvus… pour chaque techno intégrée je veux le support dans le moteur low
code. Pour les techno supportant la réplication, je veux que ce soit configurable également par la plateforme » ;
arbitrages D1–D4 ci-dessous, plan validé le même jour) · **Portée** : `backend/` (ressource `/datastores`, SPI de moteur, politique de réplication), `lowcode/`, `web/apps/{console,mcp}`, `runtime-images/datastore-admin` · **Prolonge** : [ADR 0100](0100-entrepots-geres-dans-le-namespace-du-client.md)
(lieu, sécurité et cycle de vie des ressources gérées) · **Amende** : [ADR 0100](0100-entrepots-geres-dans-le-namespace-du-client.md) §3
(« pas de haute disponibilité ») pour les seuls magasins, [ADR 0108](0108-connexion-de-chaque-ressource-geree.md)
(exception Neo4j Community) · **S'appuie sur** : [ADR 0018](0018-graal-orchestre-ses-runs-sans-crd.md) (pas d'opérateur),
[ADR 0096](0096-droits-des-ressources-de-donnees.md), [ADR 0107](0107-drapeaux-decides-a-l-execution-prealable-au-natif.md),
[ADR 0109](0109-les-jobs-lient-leurs-connexions.md), [ADR 0009](0009-lowcode-service-sans-etat.md)


## Contexte

graal ne gère que des **entrepôts SQL** (`/datawarehouses`) : PostgreSQL, MySQL, MariaDB en StatefulSet à **une
réplique** dans le namespace d'une infrastructure fiable et privée au locataire (ADR 0100), Trino dédié et Starburst.
L'ADR 0100 §3 exclut sauvegarde et haute disponibilité. Rien dans le dépôt ne gère une base graphe, vectorielle ou de
recherche (relevé du 2026-11-13 : zéro occurrence de `neo4j`, `milvus`, `qdrant`, `opensearch` hors registre §3.6, qui
cite Qdrant « en option » pour le RAG). Le seul vectoriel est le RAG interne en pgvector (ADR 0080).

Le modèle « entrepôt » est SQL de bout en bout : `tables`, `queries`, `rotate`, JDBC, console `sql/*`, outil MCP
`query_sql`. `DataWarehouseManager` (≈ 1 450 lignes) choisit déjà le moteur par une vingtaine de `instanceof`.

## Arbitrages de Vincent (2026-11-13)

| # | Question | Réponse |
|---|---|---|
| D1 | Moteurs du premier lot | **Neo4j** (graphe), **Milvus** et **Qdrant** (vecteurs), **OpenSearch** (recherche et vecteurs) |
| D2 | Mécanisme de réplication | **StatefulSets multi-réplicas rendus par graal**, réplication native de chaque moteur ; ni opérateur ni CRD (ADR 0018) |
| D3 | Neo4j | **Community** par défaut (une instance) ; **Enterprise en BYOL** : cluster configurable si le client apporte sa licence, sinon 501 |
| D4 | Niveau de configuration | **L'administrateur de la plateforme** borne chaque moteur (activé, min / max / défaut de réplicas et de copies), avec surcharge par locataire ; **l'utilisateur** choisit dans ces bornes ; les quotas comptent chaque réplique |

## Décision

### 1. Une ressource neuve, `/datastores`, à côté des entrepôts

Les magasins ne sont **pas** de nouveaux discriminants de `DataWarehouseOptions` : la moitié des opérations des
entrepôts n'auraient pas de sens, et le code des entrepôts en production ne bouge pas.

- `DataStore` : `id`, `name`, `description`, `project_id`, `infrastructure_id`, `engine` (`neo4j`, `milvus`, `qdrant`,
  `opensearch`), `family` (`graph`, `vector`, `search` ; lecture seule, déduite du moteur), `instance_type`,
  `storage_size`, `storage_class`, `replication { replicas, copies }`, `options` (discriminant `engine`), et posés par le
  serveur : `version`, `status` (`running`, `starting`, `degraded`, `stopped`, `failed`, `unknown`), `endpoints[]`,
  `tls_certificate`, `connection_id`.
- Opérations (additives dans `merged.yaml`) : `GET/POST /datastores`, `GET/PATCH/DELETE /datastores/{id}`
  (`?purge=true` supprime les volumes), `POST /datastores/{id}/start|stop`, `GET /datastores/{id}/logs`,
  `GET /datastores/{id}/inspect` (labels, collections ou index). Un `PATCH` de `replication.replicas` vaut mise à
  l'échelle.
- Droits `/datastore/create|read|edit|delete` sur le locataire (ADR 0096, mêmes rôles que les entrepôts) ;
  `ManagedResource.DATASTORE` et `DataConnection.data_store_id` : chaque magasin rattaché à un projet a sa connexion
  gérée (ADR 0108) ; quota `datastores.max`.
- **Lieu** : exactement celui de l'ADR 0100 §1 (infrastructure Kubernetes fiable, privée au locataire, namespace
  propre ; sinon 400 `INFRASTRUCTURE_WORKLOAD_UNSUPPORTED`), via `RelayedWorkloads.managedRefusal` avec un nouveau kind.
- **501** : un moteur coupé ou indisponible (image absente ou hors Harbor) répond 501 `datastore.<engine>` ;
  Neo4j Enterprise sans licence attestée, 501 `datastore.neo4j-enterprise` ; une opération pas encore livrée, 501
  `datastore.<engine>.<operation>`.

### 2. Un SPI de moteur, à côté des adaptateurs d'entrepôt

- Port `DataStoreSchedulerAdapter` (`prepare`, `create`, `scale`, `start`, `stop`, `delete`, `findStatus`), un seul
  adaptateur `KubernetesDataStoreSchedulerAdapter`. Il réutilise tels quels les utilitaires de
  `KubernetesManagedDatabaseSchedulerAdapter` ; les entrepôts ne sont pas refactorisés dans ce chantier.
- SPI `DataStoreEngine`, un bean par moteur, réunis par `DataStoreEngineRegistry` : identité et famille, motif
  d'indisponibilité, capacité de réplication (réplicas maximum, copies, mode de descente), ports clients et pairs,
  comptes, gabarits et modèle, Job d'administration, type de connexion, empreinte pour les quotas.
- Gabarits communs `datastore.service` (ClusterIP), `datastore.headless` (`publishNotReadyAddresses: true`),
  `datastore.network-policy` (ports clients depuis graal-api et les runs du locataire ; ports pairs entre membres du
  magasin seulement), et un `datastore.<engine>.statefulset` par moteur, en **`podManagementPolicy: Parallel`** : avec
  `OrderedReady`, le pod 0 attend un quorum qui ne vient jamais.
- Ordre de rendu repris du Trino dédié : StatefulSet à zéro réplique, puis Services, NetworkPolicy et Secrets
  (possédés par le StatefulSet), puis mise à l'échelle. Aucun pod sans sa policy.
- graal-api administre les moteurs en HTTP (`WebClient`, certificat auto-signé épinglé) ; aucune dépendance Java
  nouvelle. Les gestes du superutilisateur (comptes, drainage, retrait d'un nœud) passent par un Job ou un conteneur
  du namespace du client (image `runtime-images/datastore-admin`, non-root, script figé) : le superutilisateur ne
  sort jamais de ce namespace (même règle que les entrepôts).

### 3. Réplication bornée par la plateforme

- **Politique** : table `s_system.datastore_engine_policy (engine, tenant_id NULL = défaut, enabled, min_replicas,
  max_replicas, default_replicas, max_copies, editions, licence_reference, licence_attested_by, licence_attested_at)`,
  lue locataire d'abord puis défaut, comme les quotas. API `GET /datastore-engines` (politique effective et motifs
  d'indisponibilité, pour tous) ; `PUT /datastore-engines/{engine}` et `PUT/DELETE
  /tenants/{tenantId}/datastore-engines/{engine}` réservés à l'administrateur de la plateforme (comme
  `/instance-types`). Les images et interrupteurs restent dans `application.yml` (`graal.datastore.<engine>.*`).
- **Validation** : `min ≤ replicas ≤ min(max, capacité du moteur)` et `copies ≤ replicas`, sinon 400
  `DATASTORE_INVALID` qui nomme le champ.
- **Quotas** : somme des réplicas × type d'instance (plus les conteneurs annexes) dans `runs.cpu.max` /
  `runs.memory.max`, vérifiée à la création, au `start` et sur l'écart d'une montée d'échelle ; un magasin arrêté
  sort de la somme.
- **Échelle** : montée en place. Descente un pas à la fois (drainage par Job, retrait de la réplique, suppression des
  PVC des ordinaux retirés, sans quoi un vieil état de cluster revient) derrière le drapeau d'exécution
  `datastore.scale-down` (ADR 0107), en 501 tant qu'elle n'est pas prouvée sur k3d. Arrêt / reprise : 0 ↔ N.

| Moteur | Licence | Réplication v1 | Rendu et limites |
|---|---|---|---|
| Qdrant | Apache 2.0 | `replicas` = pairs (Raft) ; `copies` = `replication_factor` par défaut des collections | Image `*-unprivileged` ; pod 0 en `--uri`, les autres en `--bootstrap` via le headless ; p2p en TLS. Pas de rééquilibrage automatique des shards en open source |
| OpenSearch | Apache 2.0 | `replicas` = nœuds (1, ou 3 et plus ; 2 refusé, pas de quorum) ; `copies` → modèle d'index `auto_expand_replicas` | Toujours en mode cluster (seed hosts sur le headless) ; plugin de sécurité, utilisateurs bcrypt dans le Secret, certificat partagé. **`node.store.allow_mmap: false`** : `vm.max_map_count` ne se règle pas sous PSA restricted. Écart (revue du 2026-11-14) : `transport.enforce_hostname_verification` reste `false`, car à `true` il est sans effet mesuré sur 2.19.3 (cluster formé même avec un certificat dont aucun SAN ne couvre les nœuds) ; un pair s'authentifie par le certificat propre au magasin, seule autorité, en TLS mutuel, sujet = `nodes_dn` |
| Neo4j Community | GPLv3 | aucune (une réplique) | Pas de RBAC : pas de compte en lecture seule (voir §5) |
| Neo4j Enterprise | commerciale, BYOL | `replicas` = serveurs (3 à 7) ; `copies` = primaires (1 ou 3), le reste en secondaires | `NEO4J_ACCEPT_LICENSE_AGREEMENT` posé seulement si une attestation existe pour ce locataire ; discovery `LIST` sur le headless ; drainage `DEALLOCATE` puis `DROP SERVER` |
| Milvus | Apache 2.0 | **aucune en v1** : standalone, politique `max_replicas = 1` | Le mode distribué (etcd, stockage objet, file de messages) est hors v1 ; image dérivée si l'image officielle impose root |

### 4. Low-code : un connecteur et deux nœuds par famille, Pandas et PySpark

- Connecteurs `neo4j`, `milvus`, `qdrant`, `opensearch`. Le DAG porte **l'id de la connexion du projet**, jamais un
  hôte ni un secret : le moteur low-code reste sans état et sans secret (ADR 0009).
- graal-api dérive de chaque connexion citée une **liaison implicite** (ADR 0109, `ConnectionBindings`) :
  `LOWCODE_CONN_<ID>_URI/_USER/_PASSWORD` et le certificat épinglé en fichier ; une écriture reçoit le compte
  d'écriture si l'identité du job a `/datastore/edit`. Une connexion inconnue ou du mauvais type : 400 `JOB_INVALID`.
- Nœuds **en forme fermée** (aucun Cypher ni DSL libre ; toutes les valeurs passent par `codegen.py`, règle 9) :
  Neo4j `nodes` / `relationships` en lecture, `UNWIND … MERGE` paramétré en écriture ; Milvus et Qdrant lecture par
  collection, champs, filtre (arbre d'opérateurs existant), limite, et écriture par colonnes id / vecteur, dimension,
  métrique, mode ; OpenSearch lecture par index, champs, filtre `bool`, `search_after`, écriture `_bulk` avec
  `knn_vector` optionnel.
- Nouveau type de colonne **`vector`** (float32, dimension fixe).
- Le code généré appelle `graal_runtime.py` (`neo4j_*`, `milvus_*`, `qdrant_*`, `opensearch_*`) en **REST via
  `requests`**, déjà verrouillé dans les images : aucun paquet nouveau dans `runtime-images/python` ni `spark-py`.
- Langages : Pandas, et PySpark par le driver ; les six autres refusent nommément (`check_io`). Lignage
  `neo4j://`, `milvus://`, `qdrant://`, `opensearch://`.
- Reporté : tâche `vector_search` et nœud `embed` par la passerelle LLM (ADR 0080).

### 5. Exception à l'ADR 0108 : Neo4j Community

Neo4j Community n'a pas de contrôle d'accès par rôle : il n'existe qu'un compte. La connexion gérée d'un Neo4j
Community porte donc ce compte et n'est remise qu'aux identités qui ont `/datastore/edit` sur le magasin ; graal-api
l'ouvre en session `READ` pour `inspect`. Neo4j Enterprise a ses comptes `graal_ro` / `graal_rw` comme les autres.

**Précision du 2026-11-14 (revue de sécurité)** : la connexion gérée d'un magasin ne porte plus AUCUN secret ; tous les
comptes d'un magasin sont des secrets TENUS (`datastore_read`, `datastore_write`, `datastore_admin`), qu'aucun chemin
`/secret/read` n'ouvre. Un run reçoit le compte de lecture sous `/datastore/read`, celui d'écriture sous `/datastore/edit` ;
le compte unique de Neo4j Community est tenu sous le label d'écriture (aucun secret de lecture) et n'est remis que sous
`/datastore/edit`, lecture comprise.

## Lots

| # | Lot | Preuve exigée |
|---|---|---|
| 1 | Cette fiche | `docs/check-adr.sh` vert |
| 2 | Socle backend sans moteur : entité, changelog, droits, quotas, politique et son API, contrat, SPI, adaptateur générique (tout moteur en 501) | `mvnw verify`, `OpenApiContractCoverageTest`, tests de gestionnaire, de politique et de quota |
| 3 | **Pilote Qdrant** côté plateforme (1 et 3 pairs, TLS, clés, connexion gérée, `inspect`) | conformité des gabarits (moteur × {1, 3}), objets simulés, **run réel sur k3d en PSA restricted** avec le seul Role `graal-scheduler` |
| 4 | Qdrant dans le low-code, type `vector`, liaisons implicites, éditeur de la console | `pytest tests/unit`, ruff, e2e testcontainers, `lowcode-dag-check.py` |
| 5 | Console (`$tenant/datastores/*`, écran de politique) et outils MCP (`list/get/create/scale/start/stop_datastore`) | typecheck, lint, smoke Playwright, capture, tests MCP |
| 6 | OpenSearch | comme 3 et 4 |
| 7 | Neo4j Community, puis Enterprise BYOL | comme 3 et 4 ; Enterprise sur k3d avec une licence d'évaluation seulement |
| 8 | Milvus standalone | comme 3 et 4 |
| 9 | Descente d'échelle par moteur | k3d : 3 → 2 sans perte de données |
| 10 | `backend/CLAUDE.md`, `lowcode/CLAUDE.md`, registre des écarts (une ligne par moteur et par limite), `docs/etat.md`, handoff | — |
| 11 | l'infrastructure de l'exploitant : vérifier que le Role du namespace client couvre `statefulsets`, `persistentvolumeclaims`, `jobs`, et que Kyverno admet les images et noms de pods | contrôles de l'infrastructure de l'exploitant (action de Vincent) |

## Conséquences

- Les entrepôts SQL ne changent pas ; le contrat ne perd rien (ressource et opérations neuves seulement).
- La « réplication configurable » est réelle pour Qdrant, OpenSearch et Neo4j Enterprise, **absente** pour Neo4j
  Community et Milvus v1 : le registre des écarts et le site le disent (règle 6, ADR 0023). Aucun claim de haute
  disponibilité (positionnement, ligne « HA / SLA ») tant qu'un run k3d n'a pas montré la perte d'un pod sans perte de
  service.
- Le poids compte : le quota par défaut des runs est de 4 vCPU / 16 Go ; un OpenSearch à trois nœuds le consomme
  presque seul. La console affiche le coût avant création.
- OpenSearch sans mmap est plus lent ; un champ d'infrastructure « nœuds réglés » pourra le rouvrir.
- Le BYOL Neo4j repose sur une **attestation** de l'administrateur (référence, auteur, date), pas sur une vérification
  technique de la licence.
- Pas encore mesuré : que la règle de sortie par namespace des liaisons (ADR 0109) atteigne tous les pods d'un
  StatefulSet derrière son Service sous la CNI du paved road ; le premier run k3d du lot 3 le mesure.

## Ce qui ferait changer d'avis

- Un opérateur fourni par l'infrastructure de l'exploitant dans les namespaces clients (opérateur Neo4j, Milvus Operator) : il viendrait
  derrière un drapeau, **en plus** du chemin rendu par graal (ADR 0018), pour le mode distribué de Milvus d'abord.
- Une demande client de Milvus distribué : etcd ×3, le bucket géré comme stockage objet, et la file de messages
  embarquée de Milvus 2.6, à rendre en StatefulSets — chantier à part entière.
- Un besoin de requêtes Cypher ou DSL libres dans le low-code : il faudrait une règle de sûreté au niveau de la règle 9
  (requêtes paramétrées seulement, liste blanche de clauses), pas un champ texte.
