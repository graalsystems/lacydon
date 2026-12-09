# ADR 0021 — Les décisions ouvertes des trois dossiers de conception, tranchées

**Date** : 2026-09-28 · **Statut** : acceptée · **Portée** : `orchestrateur-runs.md` (§0.2, §0.4),
`port-sas.md` (§9) et `bridge-yarn.md` (§9)

## Contexte

Les trois dossiers de conception mergés le 28/09 (#6, #7, #9) décrivent comment « tout terminer »
(revue du 27/09, décision 1). Ils laissaient ouvertes des décisions sans lesquelles
aucun lot de la vague 3 ne peut démarrer. Vincent en a tranché quatre le 28/09. Pour les autres, il a demandé
d'avancer (« fais ce qu'il faut ») : elles suivent la recommandation du dossier, et elles restent révisables
par une nouvelle fiche.

## Décision

### 1. Tranchées par Vincent le 28/09

| # | Question | Décision |
|---|---|---|
| D-O1 | Accès des runs (Spark, PyIceberg) au catalogue Iceberg | Une **façade REST Iceberg dans graal-api**, au-dessus du catalogue JDBC. Seuls graal-api et Trino lisent PostgreSQL ; un run ne joint jamais `graal:5432`. **Amende l'[ADR 0020](0020-iceberg-catalogue-jdbc.md) §2** (amendement A-3) |
| D-O4 | Images privées des locataires (type `docker`, runtime personnalisé, registre privé) | Un **secret de pull posé par la plateforme** dans `graal-run`, jamais lu, créé ni modifié par graal-api. Le gabarit le référence par son nom (`imagePullSecrets`), et cette référence est configurable dans le chart. **Exception à la règle 9** de `backend/CLAUDE.md` : elle doit y être écrite, après la fusion des poms (C8), qui réécrit ce fichier |
| D-O9 | Portée des identifiants S3 remis à un run | **STS du RGW, spike d'abord.** Le spike S-3 vérifie sur un RGW de test que les politiques de session sont acceptées. L'activation de STS sur le Ceph de `data` est ensuite une **action de Vincent**, avec un mode opératoire écrit : `data-svr1` est le point de défaillance unique de la plateforme. D'ici là, le repli (les clés du locataire) est **affiché** dans la console et dans la documentation |
| SAS 1 | JVM du runtime SAS | **JRE 21 dans toutes les images SAS** (`sas`, `sas-spark`), bytecode 17. graal-api reste en Java 25. Si le spike K6 prouve Beam 2.76 et `beam-runners-spark-4` en JDK 25, on bascule |

### 2. Recommandation du dossier retenue par défaut

**Orchestrateur** (`orchestrateur-runs.md` §0.2) :

| # | Décision |
|---|---|
| D-O2 | Jeton de run : un JWT en variable d'environnement pour une unité bornée ; un jeton de ServiceAccount **projeté** (audience `graal-api`, 1 h) pour une unité longue |
| D-O3 | `hive` = HiveQL exécuté par **Spark SQL** sur le catalogue Iceberg (amendement A-4) |
| D-O5 | MXNet livré derrière un drapeau, image figée, avec un avertissement (projet à l'Attic) |
| D-O6 | `spring-cloud-data-flow` : les applications Task et Stream tournent **sans serveur SCDF** |
| D-O7 | Streams durables seulement avec une StorageClass dont les secrets CSI vivent hors de `graal-run` (PR infra) ; sinon, non durables, et c'est affiché |
| D-O8 | Pas de miroir PyPI ni Maven en v1 : seules les roues et les jars déposés comme bibliothèques s'installent |
| D-O10 | Seed revu (`job.cpu.max` 16, `job.memory.max` 32 Gi) et dérogation de quota de `graal-run` sur dev (PR infra 8) |
| D-O11 | Type d'espace `livecoding` retiré (400) |
| D-O12 | Plus aucune matérialisation d'entrepôt dans `graal-run` : un entrepôt devient un catalogue du Trino du chart |
| D-O13 | Runtime personnalisé : une **image référencée** en v1 (lot L-C11) ; construction depuis un Dockerfile par la CI de graal seulement si la plateforme l'accepte (L-C12), sinon 501 assumé |
| D-O14 | Bridge YARN : `ClusterIP` interne par défaut, TransportServer NGINX **joint par le VPN de l'exploitant seulement** pour un client externe, **jamais public** sans nouvelle décision ; jeton seul en v1, Kerberos au lot 6 |

Les amendements **A-1 à A-9** (§0.4) sont acceptés. Ils amendent les ADR 0018, 0019 et 0020 là où ces fiches les
contredisent ; en cas d'écart, le dossier de conception fait foi.

**Port SAS** (`port-sas.md` §9) :
- **Grammaire** : réécriture propre, sans reprise des `.g4` d'origine incertaine.
- **Procédures** :
  - TABULATE et OPTIONS passent en v1.1 ;
  - SGPLOT et SGSCATTER, qui exigent un moteur de rendu, sont à terminer après la v1 ;
  - S3, CAS, SETINIT et PRODUCT_STATUS ne seront **jamais** portés, parce qu'ils imitent un serveur Viya ou la gestion de licence de SAS (risque juridique).
- **Nom de l'espace** : « Éditeur de programmes SAS », et non « SAS Studio », qui est une marque.
- **Corpus de conformité C** (20 programmes et leurs sorties produites sous licence) : **action de Vincent**, auprès d'un client pilote. Sans lui, aucun argument commercial n'est permis.

**Bridge YARN** (`bridge-yarn.md` §9) : les recommandations de Q1 à Q12 sont retenues.

| Question | Décision |
|---|---|
| Q1 | VPN de l'exploitant seulement |
| Q2 | Jeton en v1 |
| Q3 | `yarn-bridge/` est un projet Maven à la racine, hors du réacteur backend |
| Q4 | La file vaut `<projet>` par défaut |
| Q5 | Droits de l'identifiant S3 : recommandation du dossier |
| Q6 | Contrat interne séparé, non généré dans `web/packages/api` |
| Q7 | Écarts à l'ADR 0018 et ligne de l'ADR 0019 acceptés |
| Q8 | `sqoop` par une façade Spark JDBC |
| Q9 | `hive` par Spark SQL |
| Q10 | Noms courts des types |
| Q11 | Le banc k3d mire la baseline, le quota et la LimitRange de la plateforme |
| Q12 | `PATCH /bridges/{id}` → 501 tout de suite |

## Conséquences

- La vague 3 peut démarrer dès la fusion des poms (C8). L'ordre des lots est celui des dossiers.
- **Actions de Vincent** issues de cette fiche :
  - activer STS sur le RGW de `data`, après le spike S-3 ;
  - fournir le corpus SAS C ;
  - trancher toute exposition publique du bridge.
- Le secret de pull de plateforme (D-O4) devient un changement côté plateforme hôte (pour `graal-run`), à faire passer seule, gate d'abord.

## Ce qui ferait changer d'avis

- Un spike qui échoue : S-3 pour STS, K6 pour la JVM 25 de SAS, le prototype de la façade REST Iceberg (au-delà de 20 jours).
- Un client pilote qui impose Kerberos, ou une exposition publique du bridge.
