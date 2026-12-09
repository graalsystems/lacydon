---
title: Automatiser par la CLI et Terraform
description: "Guide pas à pas : décrire un projet, son identité, ses jobs et un workflow planifié dans Terraform, livrer le code depuis la CI avec graalctl, et faire échouer la CI quand un run échoue."
---

**Objectif** : que l'état d'un projet de données vive dans un dépôt git. Terraform décrit le projet,
l'identité, les jobs et le workflow planifié ; la CI envoie le code à chaque fusion et peut faire
dépendre une étape du succès d'un run.

## Prérequis

- Terraform 1.5 ou plus, et [`graalctl`](/docs/data-platform/cli-and-terraform) ;
- une **application** (compte de service) pour Terraform et la CI, avec le rôle `Project Owner`
  sur le projet qu'elles gèrent ;
- le projet lui-même, créé une fois par une personne (console, ou `graalctl projects create --name
  Analytics` connecté avec votre compte) : voir l'encadré de l'étape 2 ;
- l'adresse de l'API (`…/api/v1`), celle du fournisseur d'identité (sans `/realms/…`) et votre
  locataire.

```bash
export GRAAL_API_URL=https://graal.example.com/api/v1
export GRAAL_KEYCLOAK_URL=https://sso.example.com
export GRAAL_TENANT=acme
export GRAAL_CLIENT_ID=terraform
export GRAAL_CLIENT_SECRET=…        # depuis le coffre de votre CI, jamais dans git
```

`graalctl` et le fournisseur Terraform lisent tous deux ces variables.

## 1. Envoyer le code, garder la clé

Le code d'un job arrive par une bibliothèque ; sa clé est une variable de Terraform :

```bash
KEY=$(graalctl libraries upload jobs/extract.py)
echo "code_library_key = \"$KEY\"" > code.auto.tfvars
echo "infrastructure_id = \"$(graalctl infrastructures list -o id | head -1)\"" >> code.auto.tfvars
echo "project_id = \"$PROJECT_ID\"" >> code.auto.tfvars
```

## 2. Décrire le projet

```hcl
terraform {
  required_providers {
    graalsystems = {
      source  = "graalsystems/graalsystems"
      version = "~> 1.4.0"
    }
  }
}

provider "graalsystems" {}   # GRAAL_API_URL, GRAAL_KEYCLOAK_URL, GRAAL_TENANT, GRAAL_CLIENT_*

variable "project_id"        { type = string }
variable "infrastructure_id" { type = string }
variable "code_library_key"  { type = string }

data "graalsystems_project" "analytics" {
  project_id = var.project_id
}

resource "graalsystems_identity" "runner" {
  name = "analytics-runner"
}

resource "graalsystems_job" "extract" {
  name        = "extract"
  project_id  = data.graalsystems_project.analytics.id
  identity_id = graalsystems_identity.runner.id

  options {
    type          = "python"
    file          = "extract.py"
    instance_type = "Standard_Development_D1_v1"
  }

  library {
    type = "file"
    key  = var.code_library_key
  }

  timeout_seconds = 1800
  max_retries     = 2
}

resource "graalsystems_job" "report" {
  name        = "report"
  project_id  = data.graalsystems_project.analytics.id
  identity_id = graalsystems_identity.runner.id

  options {
    type          = "bash"
    lines         = ["echo \"Report for $GRAAL_LOGICAL_DATE\""]
    instance_type = "Standard_Development_D0_v1"
  }
}

resource "graalsystems_workflow" "daily" {
  name        = "daily"
  project_id  = data.graalsystems_project.analytics.id
  identity_id = graalsystems_identity.runner.id

  job {
    ref        = graalsystems_job.extract.id
    name       = "extract"
    depends_on = []
  }

  job {
    ref        = graalsystems_job.report.id
    name       = "report"
    depends_on = ["extract"]
  }

  schedule {
    type              = "cron"
    cron_expression   = "0 6 * * *"
    timezone          = "Europe/Paris"
    infrastructure_id = var.infrastructure_id
  }
}
```

```bash
terraform init
terraform plan
terraform apply
```

Le projet est lu par une source de données (`data`) et non créé : un projet a besoin d'un
**propriétaire**, et l'API refuse (`400 MISSING_OWNER`) de le créer avec un jeton d'application qui
n'en désigne pas. Une personne le crée une fois ; Terraform gère tout le reste.

Le fournisseur gère projets, identités, jobs `bash`, `python` et `spark`, workflows, espaces de
travail, utilisateurs et groupes. Une modification devient un JSON Patch sur la ressource. Les autres
types de job (`dbt`, `lowcode`, `docker`…) se créent par l'API ou par `graalctl jobs create`.

:::caution[Les droits de l'identité ne se posent pas avec le jeton de Terraform]
L'API refuse qu'une application pose une affectation de rôle. Si les jobs lisent des tables ou des
secrets, un administrateur du locataire donne une fois les droits à `analytics-runner`
(voir [Sécuriser un projet](/docs/data-platform/guides/secure-project)).
:::

## 3. Ou bien : appliquer une définition par son nom

Pour un type de job que le fournisseur ne gère pas, l'API accepte une **application par nom**,
idempotente : elle crée le job si le projet n'en a pas de ce nom, le remplace sinon.

```bash
graalctl api -X PUT /projects/$PROJECT_ID/apply/jobs/dbt-marts -d @jobs/dbt-marts.json
```

Même chose pour `…/apply/workflows/{name}` et `…/apply/connections/{name}`. Aucun secret dans le
corps : un secret se désigne par son identifiant.

## 4. Livrer le code depuis la CI

Une nouvelle version du script, c'est une nouvelle bibliothèque, puis un patch du job :

```bash
KEY=$(graalctl libraries upload jobs/extract.py)
graalctl jobs patch "$JOB_ID" --set "/libraries=[{\"type\":\"file\",\"key\":\"$KEY\"}]"
```

Avec Terraform, mettez la clé dans `code.auto.tfvars` et laissez `terraform apply` faire le patch.

## 5. Faire échouer la CI quand le run échoue

```yaml
# .github/workflows/run-graal-job.yml
name: Run graal job
on:
  push:
    branches: [main]
jobs:
  run:
    runs-on: ubuntu-latest
    timeout-minutes: 70
    env:
      GRAAL_API_URL: ${{ secrets.GRAAL_API_URL }}
      GRAAL_KEYCLOAK_URL: ${{ secrets.GRAAL_KEYCLOAK_URL }}
      GRAAL_TENANT: ${{ secrets.GRAAL_TENANT }}
      GRAAL_CLIENT_ID: ${{ secrets.GRAAL_CLIENT_ID }}
      GRAAL_CLIENT_SECRET: ${{ secrets.GRAAL_CLIENT_SECRET }}
    steps:
      - name: Install graalctl
        env:
          GRAALCTL_INSTALL_DIR: ${{ runner.temp }}/graalctl
        run: |
          curl -fsSL https://raw.githubusercontent.com/graalsystems/graalctl/main/install.sh | sh
          echo "$GRAALCTL_INSTALL_DIR" >> "$GITHUB_PATH"
      - run: graalctl whoami
      - name: Run the job and stream its logs
        run: graalctl jobs run "${{ vars.GRAAL_JOB_ID }}" --follow --timeout 3600
```

Le code de sortie suit le run : `0` réussi, `1` en échec ou annulé, `124` si `--timeout` est atteint.
Un workflow se lance de même : `graalctl workflows run <id> --wait`. Ce fichier est l'exemple
[`ci-github-actions`](https://github.com/graalsystems/examples/tree/main/ci-github-actions) du dépôt
d'exemples ; il se transpose à GitLab CI ou Jenkins, seules les variables changent.

## 6. Scripter le reste avec `graalctl`

```bash
graalctl -o id jobs list --project "$PROJECT_ID"          # un identifiant par ligne
graalctl jobs get "$JOB_ID" -o json | jq .options          # les objets de l'API
graalctl api /instance-types                               # n'importe quelle opération
graalctl -v jobs run "$JOB_ID" --wait                      # chaque requête HTTP sur stderr
```

## Pièges

| Symptôme                                         | Cause                                                                                           |
| ------------------------------------------------ | ----------------------------------------------------------------------------------------------- |
| `HTTP 501 feature_disabled` à la création d'un job | Le type n'a pas d'image sur cette installation                                               |
| `400 WORKFLOW_INVALID` sur le workflow planifié  | `infrastructure_id` manquant dans `schedule`                                                    |
| `400 MISSING_OWNER` sur `graalsystems_project`   | Un jeton d'application crée un projet sans propriétaire : créez le projet avec un compte de personne |
| La CI attend indéfiniment                        | Pas de `--timeout`, ou `timeout-minutes` de la CI plus court que lui                           |
| Plusieurs infrastructures, run refusé            | Précisez `--infrastructure` ou `GRAAL_INFRASTRUCTURE`                                          |

## Aller plus loin

- [Ligne de commande et Terraform](/docs/data-platform/cli-and-terraform)
- [API REST](/docs/data-platform/api) : JSON Patch, application par nom, types de média
- [Un pipeline planifié](/docs/data-platform/guides/scheduled-pipeline)
