---
title: Vue d’ensemble de la Data Platform
description: 'La documentation de graal Data Platform, plateforme data & IA auto-hébergeable : de la source au modèle en production, sur votre infrastructure.'
---

Cette documentation est celle de **graal Data Platform** : de la source au modèle en production, sur
votre infrastructure. C'est une plateforme data & IA auto-hébergeable : elle s'installe sur votre
Kubernetes et vous emmène de l'exploration à la production, sans faire sortir vos données de votre
infrastructure. Vos équipes la pilotent depuis la console, et vos agents IA par le protocole ouvert
MCP, avec les mêmes droits.

graal édite deux produits, tous deux open source, sous licence Apache 2.0 : la Data Platform et
[graal Agentic Platform](/agentic-platform). Les deux plateformes sont indépendantes et
complémentaires ; la page [Les deux produits](/docs/products) dit ce que fait chacune et comment
elles se complètent.

## Par où commencer

| Vous voulez…                                     | Allez à                                                   |
| ------------------------------------------------ | --------------------------------------------------------- |
| situer la Data Platform parmi les deux produits  | [Les deux produits](/docs/products)                       |
| comprendre le vocabulaire avant tout le reste    | [Concepts et vocabulaire](/docs/data-platform/concepts)   |
| **un premier job qui tourne, aujourd'hui**       | [Démarrage rapide](/docs/data-platform/quickstart)        |
| voir toutes les capacités d'un coup d'œil        | [Vue d'ensemble des capacités](/docs/data-platform/scope) |
| installer la plateforme sur votre cluster        | [Installation](/docs/data-platform/installation)          |
| brancher un agent IA                             | [Agents IA (MCP)](/docs/data-platform/mcp)                |
| répondre à votre RSSI                            | [Sécurité et gouvernance](/docs/data-platform/security)   |
| comprendre pourquoi ça ne démarre pas            | [Dépannage](/docs/data-platform/troubleshooting)          |
| voir des exemples de bout en bout                | [Exemples](/docs/data-platform/examples)                  |
| partir d'un besoin et le construire pas à pas    | [Cas d'usage et guides](/docs/data-platform/use-cases)    |
| comprendre pourquoi un run a échoué              | [Comprendre un run en échec](/docs/data-platform/guides/debug-failed-run) |
| savoir ce qui est open source, et quelle version | [Éditions et versions](/docs/data-platform/editions)      |

## Ce que fait la Data Platform

- **Connecteurs** : bases relationnelles, fichiers, S3, SFTP, API REST, Hadoop et SAS, avec des
  identifiants gardés en secrets de projet.
- **Pipelines low-code** : dessiner un pipeline, l'exporter en code Pandas ou PySpark, en faire un
  job.
- **Jobs et workflows** : Python, Spark, SQL, bash, notebooks ; workflows en graphe, cron,
  déclencheurs sur événement ; logs en direct.
- **Lakehouse et SQL** : tables Apache Iceberg sur votre S3, SQL avec Trino, catalogue en couches,
  bases, tables et champs.
- **Notebooks** : Jupyter, VS Code et RStudio dans le navigateur, derrière votre SSO.
- **Machine learning** : expériences et registre de modèles, compatibles avec le client MLflow.
- **Agents IA (MCP)** : des outils de lecture et d'écriture sous le compte de l'agent, aucun outil
  de suppression activé par défaut, chaque écriture attribuée et notifiée.
- **Gouvernance** : rôles et droits par projet, groupes, audit, coûts par projet.

Le détail, famille par famille, avec les pages qui en parlent :
[vue d'ensemble des capacités](/docs/data-platform/scope).

## Pour aller plus loin

- [Démarrage rapide](/docs/data-platform/quickstart) · [Concepts](/docs/data-platform/concepts)
- [Cas d'usage et guides pas à pas](/docs/data-platform/use-cases)
- [Architecture](/docs/data-platform/architecture) · [Sécurité et gouvernance](/docs/data-platform/security)
- Pages du site : [graal Data Platform](/platform) · [Pilotée par vos agents](/ai-agents) ·
  [graal Agentic Platform](/agentic-platform) · [Comparatifs](/comparison)
