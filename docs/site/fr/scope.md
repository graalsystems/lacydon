---
title: Vue d'ensemble des capacités
description: Les dix familles de capacités de graal Data Platform, de l'ingestion à la réversibilité, avec la page du site et la page de documentation de chacune.
---

**graal Data Platform** couvre tout le cycle data & IA, de la source au modèle en production. Cette
page range ses capacités en **dix familles** et renvoie, pour chacune, à la page du site qui la
présente et à la page de documentation qui la détaille. Les capacités de
[graal Agentic Platform](/agentic-platform), le second produit de graal, sont présentées sur sa page ;
[Les deux produits](/docs/products) dit comment les deux plateformes se complètent.

## Les dix familles

| Famille                            | Ce qu'elle couvre                                                                               | Sur le site                                                                 | Dans la documentation                                                                                          |
| ---------------------------------- | ----------------------------------------------------------------------------------------------- | --------------------------------------------------------------------------- | -------------------------------------------------------------------------------------------------------------- |
| **1. Ingestion et connecteurs**    | Bases, fichiers et S3, SFTP, API REST, Hadoop, SAS, capture de changements                      | [Connecteurs](/platform/connectors)                                         | [Secrets et bibliothèques](/docs/data-platform/secrets-and-libraries)                                          |
| **2. Pipelines low-code**          | Éditeur visuel, export Pandas et PySpark, aperçu par étape, contrôles qualité                   | [Pipelines low-code](/platform/pipelines)                                   | [Jobs et workflows](/docs/data-platform/jobs-and-workflows)                                                    |
| **3. Orchestration**               | Jobs, workflows en graphe, cron, événements, backfills, reprises, alertes                       | [Orchestration](/platform/orchestration)                                    | [Jobs et workflows](/docs/data-platform/jobs-and-workflows)                                                    |
| **4. Calcul**                      | Spark distribué, types d'instance, GPU, pods restreints sans droit sur le cluster               | [Orchestration et calcul](/platform/orchestration)                          | [Images de runtime](/docs/data-platform/runtime-images)                                                        |
| **5. Lakehouse et SQL**            | Tables Apache Iceberg, SQL fédéré avec Trino, catalogue, éditeur SQL, lignage                   | [Lakehouse et SQL](/platform/lakehouse)                                     | [Données et SQL](/docs/data-platform/data-and-sql)                                                             |
| **6. Notebooks**                   | Jupyter, VS Code et RStudio dans le navigateur, SSO, assistant de code                          | [Notebooks](/platform/notebooks)                                            | [Espaces de travail](/docs/data-platform/workspaces)                                                           |
| **7. ML et IA générative**         | Expériences, registre de modèles, serving, dérive, passerelle LLM, RAG                          | [Machine learning](/platform/ml) · [IA générative](/platform/generative-ai) | [Machine learning](/docs/data-platform/ml)                                                                     |
| **8. Agents IA et gouvernance**    | Serveur MCP, comptes de service, validation humaine, SSO, RBAC, audit, coûts                    | [Agents IA](/ai-agents) · [Gouvernance](/platform/governance)               | [Agents IA (MCP)](/docs/data-platform/mcp) · [Rôles et permissions](/docs/data-platform/roles-and-permissions) |
| **9. Déploiement et exploitation** | Chart Helm, réplicas de l’API, hors ligne, OpenShift, GitOps, observabilité, multi-tenant       | [Déploiement](/deployment) · [Architecture](/architecture)                  | [Installation](/docs/data-platform/installation) · [Architecture](/docs/data-platform/architecture)            |
| **10. Ouverture et réversibilité** | Code exporté, formats ouverts, code open source (Apache 2.0), API REST OpenAPI, API MLflow, MCP | [Souveraineté](/sovereignty)                                                | [API REST](/docs/data-platform/api) · [Souveraineté et architecture](/docs/data-platform/sovereignty)          |

## Famille par famille

### 1. Ingestion et connecteurs

Bases PostgreSQL, Oracle, SQL Server et MySQL ; fichiers CSV et Parquet sur S3 ; SFTP ; API REST
en source ; pont Hadoop et HDFS ; lecture des données SAS (`.sas7bdat`) ; capture de changements
(CDC). Les identifiants d'une source sont des **secrets de projet**, jamais des champs du pipeline.

### 2. Pipelines low-code vers code

Un pipeline se dessine en glisser-déposer et s'exporte en **Pandas** ou **PySpark** : le code se
relit, se versionne et tourne sans la Data Platform. Chaque étape s'aperçoit sur un échantillon, des
contrôles qualité (non nul, unicité, plage, fraîcheur) se posent comme des étapes, et un pipeline
peut être décrit en langage naturel avant d'être relu.

### 3. Orchestration

Jobs Python, Spark, SQL, bash et notebooks, programmes SAS et types spécialisés (dbt et autres).
Workflows en graphe, planification cron, déclencheurs sur événement (arrivée d'un fichier, fin
d'un autre workflow), backfills sur une plage de dates, reprises automatiques et alertes.

### 4. Calcul

Spark distribué sur votre Kubernetes, types d'instance par projet, ordonnancement GPU. Tous les
pods respectent le profil **PSA restricted**, et la plateforme n'a besoin d'aucun droit
d'administration du cluster.

### 5. Lakehouse et SQL

Tables **Apache Iceberg** sur votre stockage S3, SQL fédéré avec **Trino**, catalogue en couches,
bases, tables et champs, éditeur SQL dans la console, lignage au niveau colonne et documentation
des jeux de données générée par IA.

### 6. Notebooks et espaces de travail

**Jupyter**, **VS Code** et **RStudio** dans le navigateur, derrière la même authentification que la
console, avec l'accès aux tables et aux buckets du projet. La console propose aussi un assistant de
code, qui utilise le modèle de langage que votre installation ou votre locataire configure.

### 7. ML et IA générative

Suivi d'expériences et registre de modèles, compatibles avec le client MLflow ; modèles servis en
REST derrière votre SSO, suivi de dérive ; passerelle LLM vers des modèles locaux ou des
fournisseurs que vous choisissez ; RAG sur vos documents.

### 8. Agents IA et gouvernance

Un **serveur MCP** que vos agents pilotent sous leur propre compte de service, un fil d'activité
en direct, la révocation d'un agent en un geste, la validation humaine des actions sensibles et
des politiques par agent. SSO OIDC, SAML et LDAP/AD, RBAC par projet et par groupe, journal
d'audit des actions humaines et des agents, secrets chiffrés, quotas et coûts par projet.

### 9. Déploiement et exploitation

Un chart Helm, installé sur votre Kubernetes ou votre OpenShift, sur site, en cloud privé ou chez
un hébergeur qualifié SecNumCloud ou certifié HDS, y compris hors ligne. GitOps, métriques
Prometheus, OpenTelemetry, un realm par locataire, marque blanche.

L'API peut tourner en plusieurs réplicas, qui se coordonnent par la base PostgreSQL de la
plateforme : l'un d'eux y est élu pour le travail de fond qui ne doit pas tourner deux fois. Le chart
installe un réplica par défaut.

La sauvegarde s'arrête à la base PostgreSQL de la plateforme elle-même (locataires, projets, droits,
identités, catalogue des tables) : elle se restaure à un instant donné quand elle est déployée par
le chart PostgreSQL du projet et que l'exploitant de votre installation a configuré son stockage de
sauvegarde. La plateforme n'offre ni sauvegarde ni restauration de vos buckets (fichiers et données
des tables), de vos bases ou de vos magasins de données, ni la restauration d'un seul locataire. Le
seul réglage voisin : un cluster PostgreSQL adopté peut recevoir son propre stockage d'archives.

### 10. Ouverture et réversibilité

Le code des pipelines s'exporte, les données restent dans des formats ouverts (Parquet, Iceberg,
S3, SQL), le code de la Data Platform est **open source, sous licence Apache 2.0**, et tout ce que
fait la console passe par une **API REST décrite en OpenAPI**. S'y ajoutent l'API MLflow, le
protocole MCP, des jobs qui tirent leur code d'un dépôt Git (dbt, dlt, dbmate, SAS), un fournisseur
Terraform et une ligne de commande.

## Si vous arrivez ici depuis un ancien lien

L'ancien site de graal publiait des tutoriels et des intégrations par outil. Ils ont été remplacés
par les familles ci-dessus :

- **dbt, Dask, Beam, Airflow** : les jobs et workflows de la famille 3,
  [Orchestration](/platform/orchestration) ;
- **Debezium** : la capture de changements de la famille 1, [Connecteurs](/platform/connectors) ;
- **Jenkins, Azure DevOps, Azure Data Factory** : l'[API REST](/docs/data-platform/api) et le GitOps de la
  famille 9 ;
- **Migration depuis Databricks** : le cas d'usage
  [migration de plateforme](/use-cases/platform-migration).

## Pour aller plus loin

- [Les deux produits](/docs/products)
- [Architecture](/docs/data-platform/architecture)
- [Sécurité et gouvernance](/docs/data-platform/security)
- [Agents IA (MCP)](/docs/data-platform/mcp)
