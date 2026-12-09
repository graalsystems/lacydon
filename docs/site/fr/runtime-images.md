---
title: Images de runtime
description: Les images d'exécution des workloads, leur base épinglée par empreinte, leur identité non privilégiée, et comment en désigner d'autres.
---

Les workloads de vos équipes — jobs et espaces de travail — tournent dans des images d'exécution
publiées séparément de la plateforme. Elles ne suivent pas le numéro de version du produit : une
correction de sécurité sur une image ne doit pas attendre une version de graal Data Platform.

## Les images de base

| Image         | Base             | Sert à                                                                      |
| ------------- | ---------------- | --------------------------------------------------------------------------- |
| `toolbox`     | Alpine           | jobs `bash` et conteneurs d'initialisation (copies, attente, préparation)   |
| `lowcode`     | Alpine           | conteneur d'initialisation des jobs `lowcode` : il récupère le code traduit |
| `python`      | Python 3.11 slim | jobs `python`, et `lowcode` traduits en Pandas                              |
| `spark-py`    | Apache Spark 3.5 | jobs `spark`                                                                |
| `jupyter`     | scipy-notebook   | espace de travail Jupyter                                                   |
| `code-server` | code-server      | espace de travail VS Code                                                   |
| `rstudio`     | rocker/rstudio   | espace de travail RStudio                                                   |

**Propriétés communes, vérifiées au build :**

- **identité non privilégiée par défaut** (uid 10001), sans avoir à forcer l'utilisateur au
  lancement ;
- **base épinglée par empreinte**, pas par étiquette mouvante : deux constructions de la même
  définition donnent la même image ;
- **testées sous contrainte restreinte simulée** (toutes capacités Linux retirées, pas de nouveau
  privilège), c'est-à-dire dans les conditions réelles d'exécution.

## D'où elles sont tirées

Les images de runtime sont **publiques** : elles ne contiennent ni code client, ni configuration,
ni secret — uniquement des paquets publics. Cela permet un tirage anonyme, sans distribuer
d'identifiants de registre aux nœuds qui exécutent les workloads. Seules exceptions, les images sous
licence tierce (les variantes GPU, sous licences NVIDIA) vivent dans un dépôt privé :
la plateforme remet à chaque run qui en a besoin un identifiant en lecture seule, supprimé avec lui.

La règle qui en découle est stricte : **rien de confidentiel, et jamais l'image d'un client, dans
ce dépôt-là**.

## Désigner une autre image

Chaque type de runtime résout son image par une table de configuration. Vous pouvez y pointer votre
propre image — par exemple une image Python durcie par votre équipe sécurité, ou dérivée de la
nôtre avec vos bibliothèques internes.

Les types spécialisés (`docker`, `dbt`, `dask`, `flink`, `ray`) se servent de la même façon :
une image par type, désignée dans cette table. Un runtime **sans image configurée répond
`501 feature_disabled`** plutôt que de tenter un lancement voué à l'échec.

## Pour aller plus loin

- [Jobs et workflows](/docs/data-platform/jobs-and-workflows)
- [Sécurité et gouvernance](/docs/data-platform/security)
- [Installation](/docs/data-platform/installation)
