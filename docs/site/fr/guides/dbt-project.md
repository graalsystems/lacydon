---
title: Un projet dbt, de l'archive au dépôt git
description: "Guide pas à pas : exécuter un projet dbt (build, run puis test), lui donner ses identifiants par des secrets, le tirer d'un dépôt git et lire son rapport d'exécution."
---

**Objectif** : faire tourner vos transformations dbt sur graal Data Platform, planifiées comme
n'importe quel job, avec leurs identifiants hors du code, et retrouver après coup le résultat de
chaque modèle et de chaque test.

## Prérequis

- `graalctl` connecté, un projet (`PROJECT_ID`) et une identité (`IDENTITY_ID`) ;
- le type `dbt` activé sur votre installation (type **spécialisé** : sans son image, l'API répond
  `501 feature_disabled`) ;
- pour un essai local : `pip install dbt-core dbt-duckdb`.

L'image `dbt` de la plateforme porte dbt-core et trois adaptateurs : **`postgres`**, **`trino`** et
**`duckdb`**. Un autre adaptateur répond `501 feature_disabled` (`dbt-adapter/<nom>`).

## 1. Partir d'un projet qui tourne sans entrepôt

L'exemple [`dbt_examples`](https://github.com/graalsystems/examples/tree/main/dbt_examples) contient un
projet minimal (`jaffle_shop/`) : deux modèles, le second construit sur le premier par `ref()`, et
des tests `unique` / `not_null`. Son profil utilise DuckDB : il tourne sans base ni identifiant.

```bash
cd examples/dbt_examples
(cd jaffle_shop && dbt build --profiles-dir .)        # essai local
tar -czf jaffle_shop.tar.gz -C jaffle_shop --exclude target --exclude logs .
```

## 2. Créer le job dbt

```bash
ARCHIVE_KEY=$(graalctl libraries upload jaffle_shop.tar.gz)

cat > job.json <<JSON
{
  "name": "dbt-jaffle-shop",
  "identity_id": "$IDENTITY_ID",
  "timeout_seconds": 1800,
  "max_retries": 0,
  "libraries": [{ "type": "file", "key": "$ARCHIVE_KEY" }],
  "options": {
    "type": "dbt",
    "command": "build",
    "instance_type": "Standard_Development_D1_v1"
  }
}
JSON
JOB_ID=$(graalctl jobs create --project "$PROJECT_ID" -f job.json -o id)
graalctl jobs run "$JOB_ID" --follow
```

Ce qui se passe dans le run :

1. l'archive (`.tar.gz`, `.tgz`, `.tar` ou `.zip`) est extraite ; une entrée qui sortirait du dossier
   du projet fait refuser l'archive ;
2. le premier `dbt_project.yml` trouvé désigne le projet, et `profiles.yml` est cherché à côté
   (`options.profile` : un autre dossier, relatif au projet) ;
3. chaque commande s'exécute à son tour, avec la cible `options.target` (`dev` par défaut) ;
4. une ligne `GRAAL_RUN_RESULTS` résume chaque commande, et devient le résultat du run dans la console.

## 3. Enchaîner les commandes

`command` accepte une suite, séparée par des espaces, des virgules, des points-virgules ou des `+` :

```json
"command": "seed run test"
```

La suite s'arrête à la première commande qui échoue. Commandes admises : `build`, `run`, `test`,
`seed`, `snapshot`, `compile`, `parse`, `debug`, `list` (`ls`), `source freshness` et
`docs generate`. Les autres sont refusées **à l'écriture du job** (`400 INVALID_DEFINITION`) :
`deps` tirerait des paquets d'internet, que les runs ne joignent pas, et `docs serve` ouvrirait un
serveur. Mettez donc vos paquets dbt dans l'archive (`dbt_packages/`).

## 4. Brancher un vrai entrepôt, sans mot de passe dans le profil

Les secrets que l'identité du job a le droit de lire, et que le job liste dans `secrets`, deviennent
des **variables d'environnement** du processus dbt. Le profil les lit par `env_var()` :

```yaml
# profiles.yml
jaffle_shop:
  target: prod
  outputs:
    prod:
      type: postgres
      host: "{{ env_var('PG_HOST') }}"
      port: 5432
      user: "{{ env_var('PG_USER') }}"
      password: "{{ env_var('PG_PASSWORD') }}"
      dbname: analytique
      schema: marts
      threads: 4
```

```bash
# un secret par valeur sensible ; son nom devient le nom de la variable
SECRET_ID=$(graalctl api /secrets -k secret \
  -d '{"name":"PG_PASSWORD","data":"<mot de passe>"}' -o json | jq -r .id)

cat > dbt-secrets.json <<JSON
[
  { "op": "add", "path": "/secrets", "value": ["$SECRET_ID"] },
  { "op": "add", "path": "/options/target", "value": "prod" },
  { "op": "add", "path": "/options/env", "value": { "PG_HOST": "pg.example.internal", "PG_USER": "dbt" } }
]
JSON
graalctl jobs patch "$JOB_ID" -f dbt-secrets.json
```

Les valeurs non sensibles (hôte, compte) vont dans `options.env` ; le mot de passe va dans un secret.
L'identité doit avoir le droit de lire le secret (rôle `Secret Reader` sur ce secret : voir
[Sécuriser un projet](/docs/data-platform/guides/secure-project)). Un nom de secret qui n'est pas un
identifiant de shell (`PG-PASSWORD`) est ignoré.

Pour la sortie d'un job vers un hôte de votre réseau, déclarez-le comme
connexion de données du projet (écran **Connexions de données**) et citez-la dans
`options.connections` : la politique réseau du run n'ouvre que ces destinations.

## 5. Tirer le projet d'un dépôt git

Plutôt qu'une archive à renvoyer à chaque modification, le job peut cloner votre dépôt à chaque run :

```json
"options": {
  "type": "dbt",
  "command": "build",
  "target": "prod",
  "repository": {
    "type": "git",
    "url": "https://git.example.com/data/analytique.git",
    "revision": "main",
    "username": "graal-lecture",
    "password": "<jeton de lecture>"
  },
  "project_dir": "transformations",
  "instance_type": "Standard_Development_D1_v1"
}
```

- `url` en `https` ; le mot de passe est scellé dans le job, jamais relu ;
- `project_dir` et `profile` sont alors **relatifs au dépôt** (sans `/` en tête, sans `..`) ;
- le clone est fait par un conteneur d'initialisation de la plateforme : l'image dbt n'a pas git.

## 6. Lire le rapport d'exécution

```bash
RUN_ID=$(graalctl runs list --job "$JOB_ID" -o id | head -1)
graalctl api /jobs/$JOB_ID/runs/$RUN_ID/report
```

Le rapport donne, par modèle et par test, l'issue, la durée, le nombre de lignes touchées et le
message ; il est gardé 30 jours. Le **lignage** des modèles (sources → modèles) est émis par le run
et rejoint le graphe de lignage de la plateforme (écran **Lignage** de la console).

## Variantes

- **Sur le lac Iceberg via Trino** : profil `type: trino` pointé sur le Trino de votre organisation,
  identifiants en secrets comme à l'étape 4.
- **Fraîcheur des sources** : `"command": "source freshness build"` arrête la suite si une source est
  périmée.
- **Planifier après le chargement** : une étape `job` du dbt dans un
  [workflow](/docs/data-platform/guides/scheduled-pipeline), qui dépend du job d'ingestion.

## Pièges

| Symptôme                                              | Cause                                                                                      |
| ----------------------------------------------------- | ------------------------------------------------------------------------------------------ |
| `400 INVALID_DEFINITION` : commande dbt non autorisée | `deps`, `docs serve` ou une faute de frappe dans `command`                                 |
| `aucun dbt_project.yml dans /workspace`               | L'archive n'est pas dans `libraries`, ou son contenu est dans un sous-dossier trop profond |
| `pas de profiles.yml dans …`                          | Le profil n'est pas à côté du projet : posez `options.profile`                            |
| `Env var required but not provided: 'PG_PASSWORD'`    | Le secret n'est pas listé dans `secrets`, ou l'identité n'a pas le droit de le lire       |
| `501 feature_disabled` (`dbt-adapter/…`)              | Adaptateur absent de l'image : `postgres`, `trino` et `duckdb` seulement                   |

## Aller plus loin

- [Secrets et bibliothèques](/docs/data-platform/secrets-and-libraries)
- [Un pipeline planifié](/docs/data-platform/guides/scheduled-pipeline)
- [Le catalogue de données](/docs/data-platform/catalog) : lignage et qualité
