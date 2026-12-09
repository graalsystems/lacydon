---
title: Des notebooks partagés en équipe, puis en production
description: "Guide pas à pas : donner un projet à une équipe par un groupe, ouvrir un Jupyter rattaché au projet, puis faire tourner le notebook seul, paramétré et planifié, comme un job."
---

**Objectif** : une équipe de data scientists travaille dans un même projet, chacun dans son
Jupyter ou son VS Code, sans copier d'identifiants ; le notebook qui donne satisfaction devient un
job planifié, sans être réécrit.

## Prérequis

- le rôle `Tenant Administrator` (étape 1) ou `Project Owner` (étapes 2 et suivantes) ;
- `graalctl` connecté, un projet (`PROJECT_ID`), une infrastructure (`INFRA_ID`) ;
- les espaces de travail activés sur votre installation.

## 1. Donner le projet à l'équipe, par un groupe

Nommer les personnes une à une ne tient pas au-delà de trois. Créez un groupe, mettez-y l'équipe,
donnez au groupe un rôle sur le projet :

```bash
GROUP_ID=$(graalctl api /groups -k group -d '{"name":"data-science"}' -o json | jq -r .id)

for USER_ID in "$ALICE_ID" "$BRUNO_ID"; do          # identifiants : graalctl api /users
  graalctl api -X PUT /groups/$GROUP_ID/users/$USER_ID
done

ROLE_ID=$(graalctl api /roles -q size=200 -o json \
  | jq -r '(.content? // .)[] | select(.name == "Project Contributor") | .id')
cat > assignment.json <<JSON
{ "role_id": "$ROLE_ID", "principal_type": "group", "principal_id": "$GROUP_ID",
  "resource_type": "project", "resource_id": "$PROJECT_ID" }
JSON
graalctl api /assignments -k assignment -d @assignment.json
```

Si votre annuaire est fédéré (SAML, LDAP, Active Directory), les groupes en viennent : l'affectation
se pose sur le groupe fédéré, et l'arrivée ou le départ d'une personne se règle dans l'annuaire.

## 2. Ouvrir un Jupyter rattaché au projet

```bash
cat > workspace.json <<JSON
{
  "name": "exploration-ventes",
  "type": "jupyter",
  "project_id": "$PROJECT_ID",
  "instance_type": "Standard_Development_D1_v1",
  "infrastructure_id": "$INFRA_ID"
}
JSON
WS=$(graalctl api /workspaces -k workspace -d @workspace.json -o json | jq -r .id)
graalctl api /workspaces/$WS -o json | jq '{status, public_url}'
```

Le statut passe de `starting` à `running`, puis `public_url` donne l'adresse. Elle s'ouvre derrière
la même authentification que la console : pas de second mot de passe.

`type` vaut `jupyter`, `vscode`, `rstudio` ou `zeppelin` pour écrire du code, `superset`, `metabase`
ou `grafana` pour les tableaux de bord. Dans la console : **Espaces de travail → Jupyter**, avec le
champ « Projet ».

**Rattaché à un projet**, l'espace s'ouvre et se modifie par quiconque peut modifier le projet :
avec l'affectation de l'étape 1, toute l'équipe y a accès. Sans projet, seuls les porteurs d'un rôle sur l'espace lui-même y accèdent.

## 3. Mettre en pause le soir, reprendre le matin

Un espace consomme le quota du projet tant qu'il tourne. Arrêtez-le, les fichiers restent :

```bash
graalctl api -X POST /workspaces/$WS/stop
graalctl api -X POST /workspaces/$WS/start     # le lendemain, fichiers retrouvés tels quels
```

Un agent IA peut faire de même (`stop_workspace`, `start_workspace`) : c'est réversible, donc permis
par défaut.

## 4. Du notebook au job : exécuter le notebook seul

Quand le notebook est prêt, téléchargez-le depuis Jupyter (`rapport_ventes.ipynb`) et marquez la
cellule de paramètres : dans Jupyter, ajoutez l'étiquette `parameters` à la cellule qui porte les
valeurs par défaut.

```python
# cellule étiquetée « parameters »
region = "all"
quantite_min = 50
```

Puis créez un job de type `notebook` :

```bash
NB_KEY=$(graalctl libraries upload rapport_ventes.ipynb)

cat > job.json <<JSON
{
  "name": "rapport-ventes",
  "identity_id": "$IDENTITY_ID",
  "timeout_seconds": 1800,
  "max_retries": 0,
  "libraries": [{ "type": "file", "key": "$NB_KEY" }],
  "options": {
    "type": "notebook",
    "notebook": "rapport_ventes.ipynb",
    "parameters": { "region": "Bretagne", "quantite_min": 50 },
    "cell_timeout_seconds": 300,
    "experiment": "rapports",
    "instance_type": "Standard_Development_D1_v1"
  }
}
JSON
JOB_ID=$(graalctl jobs create --project "$PROJECT_ID" -f job.json -o id)
graalctl jobs run "$JOB_ID" --follow
```

- les `parameters` du job sont injectés dans une cellule ajoutée juste après celle étiquetée
  `parameters` (la convention de papermill) : ils remplacent les valeurs par défaut ;
- le run échoue si une cellule lève une exception, ou si elle dure plus de `cell_timeout_seconds` ;
- le résultat du run donne le nombre de cellules exécutées et la dernière sortie ;
- quand MLflow est activé, le notebook exécuté et son rendu HTML sont rangés comme artefacts d'un run
  de l'expérience `experiment` du projet (`notebooks` par défaut) : chaque exécution garde sa trace ;
- dans un run de notebook, le module `graal` est fourni : `graal.read_table("ventes")`.

L'exemple [`notebook_example`](https://github.com/graalsystems/examples/tree/main/notebook_example)
du dépôt d'exemples se déploie en une commande et se termine sur `TOTAL REVENUE 1911.0`.

## 5. Planifier le notebook

```bash
graalctl jobs schedule "$JOB_ID" "0 7 * * 1"      # chaque lundi à 7 h
```

## Variantes

- **Tableaux de bord pour les métiers** : un espace `superset` ou `metabase` rattaché au projet
  interroge l'entrepôt SQL du projet ; votre outil BI garde aussi l'accès JDBC de Trino.
- **Un notebook sans fichier à envoyer** : `options.source` prend le notebook lui-même (JSON nbformat 4,
  512 Kio au plus) à la place de `options.notebook`.
- **Le notebook comme étape d'un pipeline** : voir [Un pipeline planifié](/docs/data-platform/guides/scheduled-pipeline).

## Pièges

| Symptôme                                         | Cause                                                                                           |
| ------------------------------------------------ | ----------------------------------------------------------------------------------------------- |
| `400 MISSING_OWNER` en créant l'espace           | Vous créez avec un jeton d'application : précisez `owner`, ou créez-le avec votre compte       |
| Un collègue ne voit pas l'espace                 | L'espace n'est pas rattaché au projet, ou son groupe n'a pas de rôle qui modifie le projet     |
| Les paramètres du job n'ont pas d'effet          | Aucune cellule n'a l'étiquette `parameters`                                                     |
| `501 feature_disabled` sur le job                | Le type `notebook` n'a pas d'image sur votre installation                                       |

## Aller plus loin

- [Espaces de travail](/docs/data-platform/workspaces)
- [Entraîner et servir un modèle](/docs/data-platform/guides/train-and-serve-model)
- [Sécuriser un projet](/docs/data-platform/guides/secure-project)
