---
title: Cas d'usage et guides
description: "Du besoin métier au guide pas à pas : quelle combinaison de jobs, de workflows, de tables, de modèles et d'agents répond à quel besoin, et par où commencer."
---

Cette page part de ce que vous voulez obtenir et renvoie au guide qui le construit, pas à pas, avec
les commandes exactes. Chaque guide part d'une installation qui répond et d'un compte dans votre
locataire ; le [démarrage rapide](/docs/data-platform/quickstart) en est le prérequis commun.

## Par besoin

| Vous voulez…                                                                  | Le guide                                                                                      | Ce qu'il emploie                                                      |
| ----------------------------------------------------------------------------- | --------------------------------------------------------------------------------------------- | --------------------------------------------------------------------- |
| charger un fichier d'un partenaire et le rendre interrogeable en SQL          | [Ingérer un CSV et l'interroger en SQL](/docs/data-platform/guides/csv-to-sql)                | job Python, module `graal`, table Iceberg, Trino du locataire          |
| un traitement quotidien fiable, qui s'arrête sur une donnée fausse            | [Un pipeline planifié, avec reprises et alertes](/docs/data-platform/guides/scheduled-pipeline) | workflow, reprises par étape, contrôle qualité, cron, alertes        |
| lancer un traitement quand un fichier arrive, ou quand un autre système le dit | [Déclencher sur un événement, rejouer le passé](/docs/data-platform/guides/event-triggers-and-backfills) | déclencheurs bucket, fin de run, webhook signé ; backfill      |
| corriger un mois de traitements passés                                        | [Déclencher sur un événement, rejouer le passé](/docs/data-platform/guides/event-triggers-and-backfills) | backfill, `GRAAL_LOGICAL_DATE`                                 |
| reprendre des traitements Spark existants                                     | [Un job Spark ou PySpark](/docs/data-platform/guides/spark-job)                               | type `spark`, mode local et distribué, catalogue `graal`              |
| reprendre des pipelines Apache Beam                                           | [Un pipeline Apache Beam](/docs/data-platform/guides/beam-pipeline)                           | type `beam`, DirectRunner, FlinkRunner, Java et Python                |
| industrialiser des transformations SQL déjà écrites en dbt                    | [Un projet dbt](/docs/data-platform/guides/dbt-project)                                       | type `dbt`, secrets en variables, dépôt git, rapport d'exécution      |
| rendre les documents d'un client interrogeables, avec leurs permissions       | [Un corpus documentaire dans un magasin Ecphoria](/docs/data-platform/guides/document-corpus) | jobs `dlt`, magasin géré `ecphoria`, permissions de la source, reprises |
| donner à une équipe de data scientists un environnement commun                 | [Des notebooks partagés en équipe](/docs/data-platform/guides/team-notebooks)                 | groupes, Jupyter rattaché au projet, job `notebook` paramétré         |
| mettre un modèle en production et le surveiller                               | [Entraîner, enregistrer et servir un modèle](/docs/data-platform/guides/train-and-serve-model) | client MLflow, registre, endpoint REST, dérive                       |
| confier des tâches d'exploitation ou de documentation à un agent IA           | [Brancher un agent IA par le serveur MCP](/docs/data-platform/guides/ai-agent-mcp)            | compte de service, OAuth, outils MCP, audit                           |
| tenir la plateforme dans git et dans la CI                                    | [Automatiser par la CLI et Terraform](/docs/data-platform/guides/automate-cli-terraform)      | Terraform, `graalctl`, application par nom, GitHub Actions            |
| répondre aux questions de votre RSSI                                          | [Sécuriser un projet](/docs/data-platform/guides/secure-project)                              | groupes, identité minimale, secrets, révocation, audit, Kerberos      |
| savoir pourquoi un run a échoué cette nuit                                    | [Comprendre un run en échec](/docs/data-platform/guides/debug-failed-run)                     | statut, événements, journal, rapport, relance                         |

## Par profil

**Data engineer.** Commencez par [le CSV en SQL](/docs/data-platform/guides/csv-to-sql), puis
[le pipeline planifié](/docs/data-platform/guides/scheduled-pipeline). Selon votre existant :
[Spark](/docs/data-platform/guides/spark-job), [Beam](/docs/data-platform/guides/beam-pipeline) ou
[dbt](/docs/data-platform/guides/dbt-project). Gardez sous la main
[Comprendre un run en échec](/docs/data-platform/guides/debug-failed-run).

**Data scientist.** [Les notebooks partagés](/docs/data-platform/guides/team-notebooks), puis
[entraîner et servir un modèle](/docs/data-platform/guides/train-and-serve-model). Le projet d'exemple
[`demand-forecast`](https://github.com/graalsystems/examples/tree/main/projects/demand-forecast)
assemble les deux en un pipeline hebdomadaire.

**Équipe plateforme et exploitation.** [Automatiser par la CLI et Terraform](/docs/data-platform/guides/automate-cli-terraform),
[sécuriser un projet](/docs/data-platform/guides/secure-project), puis
[brancher un agent IA](/docs/data-platform/guides/ai-agent-mcp) pour le premier tri des incidents.

**RSSI et gouvernance.** [Sécuriser un projet](/docs/data-platform/guides/secure-project), puis
[Sécurité et gouvernance](/docs/data-platform/security) et
[Souveraineté et architecture](/docs/data-platform/sovereignty).

## Des cas métier complets

Les guides ci-dessus montrent chacun une brique. Les pages de cas d'usage du site les assemblent
autour d'un besoin métier :

- [Prévoir la consommation électrique, chaque matin](/use-cases/energy-forecasting) : ingestion,
  pipeline planifié, modèle servi ;
- [Maintenance prédictive : alerter avant l'arrêt](/use-cases/predictive-maintenance) ;
- [Fraude et sinistres : des scores expliqués](/use-cases/fraud-and-claims) ;
- [Du datalab à la production, sans réécriture](/use-cases/datalab-to-production) : notebooks, puis
  jobs planifiés ;
- [Assistant documentaire souverain, sur vos documents](/use-cases/document-assistant) ;
- [Migrer depuis Saagie, Hadoop ou un SaaS data](/use-cases/platform-migration) : Spark, HiveQL,
  Kerberos.

Avec [graal Agentic Platform](/agentic-platform), les cas [Data + Agentic](/use-cases/data-agentic)
montrent un agent qui opère la Data Platform par son serveur MCP, sous validation humaine.

## Le code des exemples

Le dépôt [github.com/graalsystems/examples](https://github.com/graalsystems/examples) contient un
exemple par type de job, chacun avec son `job.json`, et deux projets complets
(`energy-consumption`, `demand-forecast`) qui se déploient en une commande. Les guides s'y réfèrent.

## Pour aller plus loin

- [Démarrage rapide](/docs/data-platform/quickstart)
- [Concepts et vocabulaire](/docs/data-platform/concepts)
- [Vue d'ensemble des capacités](/docs/data-platform/scope)
