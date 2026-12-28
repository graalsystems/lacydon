---
title: Espaces de travail
description: "Jupyter, VS Code, RStudio, Zeppelin, Superset, Metabase et Grafana dans le navigateur, derrière une seule passerelle et l'authentification de la console."
---

graal Data Platform propose sept espaces de travail : **Jupyter**, **VS Code**, **RStudio** et
**Zeppelin** pour écrire du code, **Superset**, **Metabase** et **Grafana** pour les tableaux de bord.
Ils partagent la mécanique d'ordonnancement des jobs : un espace est un pod lancé dans le namespace
d'exécution, sous les mêmes contraintes de sécurité et le même quota de projet.

## Jupyter

Le notebook que réclame en premier une équipe de data scientists. L'image embarque les
bibliothèques utiles au quotidien : manipulation de données, accès au stockage objet, client
**Trino** pour interroger l'entrepôt, et client **MLflow** pour tracer les expériences.

## VS Code

`code-server`, pour le data engineer qui édite du code plutôt que des cellules. Même image de base,
même stockage, même identité.

## RStudio

RStudio Server, pour les équipes qui travaillent en R. Il s'ouvre depuis la console, derrière la
même passerelle et la même authentification que Jupyter et VS Code.

## Zeppelin

Le notebook à paragraphes que connaissent les équipes venues d'Hadoop, dans le navigateur, derrière
la même passerelle.

## Superset, Metabase et Grafana

Les tableaux de bord, ouverts comme un espace de travail du projet : Superset et Metabase pour
l'analyse et les rapports, Grafana pour les séries temporelles et la supervision. Chacun interroge
l'entrepôt SQL du projet, avec les droits du projet.

## Ouvrir un espace

Depuis la console (**Espaces de travail**), ou par l'API, avec `type` parmi `jupyter`, `vscode`,
`rstudio`, `zeppelin`, `superset`, `metabase` et `grafana` :

```bash
curl -s -X POST "$GRAAL_API/workspaces" \
  -H "Authorization: Bearer $TOKEN" -H "X-Tenant: $TENANT" \
  -H 'Content-Type: application/vnd.graal.systems.v1.workspace+json' \
  -d "{\"name\":\"exploration\",\"type\":\"jupyter\",\"project_id\":\"$PROJECT_ID\",
       \"instance_type\":\"Standard_Development_D1_v1\",\"infrastructure_id\":\"$INFRA_ID\"}"
# puis GET /workspaces/{id} : status (starting, running ; unknown si son cluster ne répond pas) et public_url
# POST /workspaces/{id}/stop met en pause (fichiers gardés), POST /workspaces/{id}/start relance
```

Un espace **rattaché à un projet** (`project_id`) s'ouvre et se modifie par quiconque peut modifier
ce projet : c'est la façon de le partager avec une équipe. Le guide
[Des notebooks partagés en équipe](/docs/data-platform/guides/team-notebooks) va du groupe d'équipe
au notebook planifié comme un job.

## Une seule porte

Tous les espaces sont servis derrière **une seule passerelle**. Conséquence concrète pour votre
équipe réseau : **un seul point d'entrée à ouvrir**, et **une seule authentification** — celle de
la console. Pas de mot de passe par outil, pas de second annuaire.

## Les données du projet, sans copier un identifiant

Un espace s'ouvre **dans un projet** : il voit les tables, les buckets et les secrets de ce projet,
avec les droits de la personne qui l'ouvre. Un notebook qui doit tourner seul devient un job,
planifiable et suivi comme les autres (voir [jobs et workflows](/docs/data-platform/jobs-and-workflows)).

## La visualisation reste la vôtre

Superset, Metabase et Grafana sont fournis comme espaces de travail ; vous gardez aussi votre outil de
tableaux de bord : Trino expose un accès **JDBC standard**, que votre outil BI interroge directement.

## Pour aller plus loin

- [Des notebooks partagés en équipe](/docs/data-platform/guides/team-notebooks) — le guide pas à pas
- [Notebooks](/platform/notebooks), la page du site
- [Images de runtime](/docs/data-platform/runtime-images)
- [Données et SQL](/docs/data-platform/data-and-sql)
- [Sécurité et gouvernance](/docs/data-platform/security)
