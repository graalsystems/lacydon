---
title: Automate with the CLI and Terraform
description: "Step-by-step guide: describe a project, its identity, its jobs and a scheduled workflow in Terraform, ship the code from CI with graalctl, and make CI fail when a run fails."
---

**Goal**: keep the state of a data project in a git repository. Terraform describes the project,
the identity, the jobs and the scheduled workflow; CI uploads the code on every merge and can make a
step depend on a run's success.

## Prerequisites

- Terraform 1.5 or later, and [`graalctl`](/en/docs/data-platform/cli-and-terraform);
- an **application** (service account) for Terraform and CI, with the `Project Owner` role on the
  project they manage;
- the project itself, created once by a person (console, or `graalctl projects create --name
  Analytics` signed in with your account): see the callout in step 2;
- the API address (`…/api/v1`), the identity provider's address (without `/realms/…`) and your
  tenant.

```bash
export GRAAL_API_URL=https://graal.example.com/api/v1
export GRAAL_KEYCLOAK_URL=https://sso.example.com
export GRAAL_TENANT=acme
export GRAAL_CLIENT_ID=terraform
export GRAAL_CLIENT_SECRET=…        # from your CI's vault, never in git
```

`graalctl` and the Terraform provider both read these variables.

## 1. Upload the code, keep the key

A job's code arrives through a library; its key is a Terraform variable:

```bash
KEY=$(graalctl libraries upload jobs/extract.py)
echo "code_library_key = \"$KEY\"" > code.auto.tfvars
echo "infrastructure_id = \"$(graalctl infrastructures list -o id | head -1)\"" >> code.auto.tfvars
echo "project_id = \"$PROJECT_ID\"" >> code.auto.tfvars
```

## 2. Describe the project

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

The project is read through a data source (`data`), not created: a project needs an **owner**, and
the API refuses (`400 MISSING_OWNER`) to create one with an application token that does not name
one. A person creates it once; Terraform manages everything else.

The provider manages projects, identities, `bash`, `python` and `spark` jobs, workflows, workspaces,
users and groups. A change becomes a JSON Patch on the resource. The other job types (`dbt`,
`lowcode`, `docker`…) are created through the API or with `graalctl jobs create`.

:::caution[The identity's rights are not set with Terraform's token]
The API refuses to let an application make a role assignment. If the jobs read tables or secrets, a
tenant administrator gives `analytics-runner` its rights once
(see [Secure a project](/en/docs/data-platform/guides/secure-project)).
:::

## 3. Or: apply a definition by its name

For a job type the provider does not manage, the API accepts an idempotent **apply by name**: it
creates the job if the project has none with that name, and replaces it otherwise.

```bash
graalctl api -X PUT /projects/$PROJECT_ID/apply/jobs/dbt-marts -d @jobs/dbt-marts.json
```

The same goes for `…/apply/workflows/{name}` and `…/apply/connections/{name}`. No secret in the
body: a secret is referenced by its identifier.

## 4. Ship the code from CI

A new version of the script is a new library, then a patch of the job:

```bash
KEY=$(graalctl libraries upload jobs/extract.py)
graalctl jobs patch "$JOB_ID" --set "/libraries=[{\"type\":\"file\",\"key\":\"$KEY\"}]"
```

With Terraform, put the key in `code.auto.tfvars` and let `terraform apply` do the patch.

## 5. Make CI fail when the run fails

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

The exit code follows the run: `0` succeeded, `1` failed or cancelled, `124` if `--timeout` is
reached. A workflow is started the same way: `graalctl workflows run <id> --wait`. This file is the
[`ci-github-actions`](https://github.com/graalsystems/examples/tree/main/ci-github-actions) example
from the examples repository; it carries over to GitLab CI or Jenkins, only the variables change.

## 6. Script the rest with `graalctl`

```bash
graalctl -o id jobs list --project "$PROJECT_ID"          # one identifier per line
graalctl jobs get "$JOB_ID" -o json | jq .options          # the API objects
graalctl api /instance-types                               # any operation
graalctl -v jobs run "$JOB_ID" --wait                      # every HTTP request on stderr
```

## Pitfalls

| Symptom                                          | Cause                                                                                           |
| ------------------------------------------------ | ----------------------------------------------------------------------------------------------- |
| `HTTP 501 feature_disabled` when creating a job  | The type has no image on this installation                                                      |
| `400 WORKFLOW_INVALID` on the scheduled workflow | `infrastructure_id` missing from `schedule`                                                     |
| `400 MISSING_OWNER` on `graalsystems_project`    | An application token creates a project without an owner: create the project with a person's account |
| CI waits forever                                 | No `--timeout`, or CI's `timeout-minutes` shorter than it                                       |
| Several infrastructures, run refused             | Specify `--infrastructure` or `GRAAL_INFRASTRUCTURE`                                            |

## Going further

- [Command line and Terraform](/en/docs/data-platform/cli-and-terraform)
- [REST API](/en/docs/data-platform/api): JSON Patch, apply by name, media types
- [A scheduled pipeline](/en/docs/data-platform/guides/scheduled-pipeline)
