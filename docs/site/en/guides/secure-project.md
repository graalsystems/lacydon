---
title: Secure a project, from the team to the secret
description: "Step-by-step guide: rights by group, a run identity that has only what it needs, a database password delivered to a job without showing up anywhere, an access removed, and the audit that proves it."
---

**Goal**: set up a project you can show to your CISO. People get their rights through their group;
jobs run under an identity with minimal rights; a database password appears neither in the code nor
in the job definition; a departure is handled by a revocation; the audit log says who did what.

## Prerequisites

- the `Tenant Administrator` role;
- `graalctl` signed in **with your account** (an application cannot make an assignment);
- a project (`PROJECT_ID`).

An assignment binds a **role** to a **principal** on a **resource**. A small function saves you from
repeating the request body:

```bash
role_id() {
  graalctl api /roles -q size=200 -o json | jq -r --arg n "$1" '(.content? // .)[] | select(.name == $n) | .id'
}
grant() {   # grant "<role>" <user|group|client> <principal> <resource type> <resource>
  jq -n --arg r "$(role_id "$1")" --arg pt "$2" --arg p "$3" --arg t "$4" --arg i "$5" \
    '{role_id: $r, principal_type: $pt, principal_id: $p, resource_type: $t, resource_id: $i}' \
    | graalctl api /assignments -k assignment -d @- -o json | jq -r .id
}
```

`graalctl api /roles` gives your installation's role catalog; `GET /roles/{id}/permissions`, each
role's permissions.

## 1. People: by group, on the project

```bash
DS=$(graalctl api /groups -k group -d '{"name":"data-science"}' -o json | jq -r .id)
LECT=$(graalctl api /groups -k group -d '{"name":"metier-lecture"}' -o json | jq -r .id)

grant "Project Contributor" group "$DS"   project "$PROJECT_ID"
grant "Project Reader"      group "$LECT" project "$PROJECT_ID"
```

Add people to the groups (`PUT /groups/{groupId}/users/{userId}`), or let them come from your
federated directory (SAML, LDAP, Active Directory, OIDC: the console's **Settings** screen, on the
administrator side; SCIM provisioning is also available).

## 2. The run identity: only what is needed

Jobs do not run under the account of whoever created them, but under an **identity**. Give it what
the runs need, nothing more:

```bash
RUNNER=$(graalctl api /identities -k identity -d '{"name":"ventes-runner"}' -o json | jq -r .id)
TENANT=$(graalctl whoami -o json | jq -r .tenant)

grant "Catalog Reader"        client "$RUNNER" tenant         "$TENANT"     # read tables by their name
grant "Infrastructure Reader" client "$RUNNER" infrastructure "$INFRA_ID"   # be placed on the infrastructure
```

- `Catalog Contributor` instead of `Catalog Reader` if the jobs **write** tables;
- `Project Contributor` on the project if the identity runs a workflow that starts the project's
  jobs;
- the `Job Reader` role on each job is granted to the identity **automatically** when the job is
  created: it is what lets the run fetch its code and its secrets.

## 3. A database password, delivered to the job without lying around anywhere

```bash
# 1. the secret; its name will become the variable name in the run
SECRET=$(graalctl api /secrets -k secret \
  -d '{"name":"PG_PASSWORD","data":"<password>","description":"Analytics database, read account"}' \
  -o json | jq -r .id)

# 2. the identity's right to read it
grant "Secret Reader" client "$RUNNER" secret "$SECRET"

# 3. the job references it by its identifier
graalctl jobs patch "$JOB_ID" -f - <<JSON
[{ "op": "add", "path": "/secrets", "value": ["$SECRET"] },
 { "op": "add", "path": "/options/env", "value": { "PG_HOST": "pg.example.internal", "PG_USER": "lecture" } }]
JSON
```

In the run, the code reads an environment variable (here with `psycopg`, to put in the job's
`requirements.txt`):

```python
import os
import psycopg

with psycopg.connect(host=os.environ["PG_HOST"], user=os.environ["PG_USER"],
                     password=os.environ["PG_PASSWORD"], dbname="analytique") as conn:
    ...
```

What happened: at startup, an init container calls the API back **under the job's identity**,
fetches the referenced secrets **that this identity is entitled to**, and drops them into
`/workspace/secrets/unseal.properties`; the launch script exports them as the program's environment
variables. The secret is not in the job definition, nor in the pod specification, nor in a
ConfigMap, and the console never reads it back.

**Change the password** without touching the job:

```bash
graalctl api -X PATCH /secrets/$SECRET -d '[{"op":"replace","path":"/data","value":"<new>"}]'
```

The next run receives the new value.

## 4. Access for a script or an agent

A script that runs with a person's token stops working the day they leave, and carries all their
rights. Create an **application**:

```bash
APP=$(graalctl api /applications -k application -d '{"name":"export-bi"}' -o json)
APP_ID=$(echo "$APP" | jq -r .id)
echo "$APP" | jq -r .remote_application_secret     # returned only once: into the vault
grant "Project Reader" client "$APP_ID" project "$PROJECT_ID"
```

Its credentials (`client_id` = the application's `id`) are used for the `client_credentials` flow,
for `graalctl login --client-id`, for Terraform and for the
[MCP server](/en/docs/data-platform/guides/ai-agent-mcp).

## 5. Remove an access

**You revoke an assignment, never a role**: deleting the role would remove it from everyone.

```bash
graalctl api "/assignments" -q resource_type=project -q resource_id=$PROJECT_ID   # the project's assignments
graalctl api -X DELETE /assignments/<ASSIGNMENT_ID>
```

For a person who leaves, remove them from the group (or from the directory): their rights go with
them. For an application, delete it (`DELETE /applications/{applicationId}`).

## 6. The audit: who did what

```bash
graalctl api /audit/actions -q project_id=$PROJECT_ID -q kind=WRITE -q limit=50
graalctl api /audit/actions -q actor=AGENT                    # AI agents only
graalctl api /audit/actions -q result=DENIED                 # refusals only
```

Each line ties an action to its actor (person, agent or device) and to its resource. The following
pages are read through the cursor in the `X-Cursor` header; `GET /audit/actions/export` exports a
whole period. In the console: the **Audit trail** screen.

## 7. For Kerberos tools

If your teams use tools that speak Kerberos (Spark, Hive, HDFS, a JDBC client), your tenant can have
a KDC managed by the platform. The workstation `graal` CLI gets a ticket through SSO, with no
Kerberos password:

```bash
graal login            # tenant SSO: a code to enter in the browser
eval "$(graal kinit)"  # ticket from the managed KDC, exported into the shell
graal whoami           # tenant, realm, user, end of session
```

See [Command line and Terraform](/en/docs/data-platform/cli-and-terraform).

## Pitfalls

| Symptom                                                    | Cause                                                                                               |
| ---------------------------------------------------------- | --------------------------------------------------------------------------------------------------- |
| `KeyError: 'PG_PASSWORD'` in the run, no error anywhere else | The identity does not have `Secret Reader` on the secret: a secret without the right is **omitted**, without an error |
| The secret's variable does not exist                       | The secret's name is not a shell identifier (`PG-PASSWORD`): it is ignored                          |
| `400 MISSING_PARAMETER` on `POST /assignments`             | One of the five fields is missing (`role_id`, `principal_type`, `principal_id`, `resource_type`, `resource_id`) |
| `UNAUTHORIZED` when making an assignment                   | You are signed in with an application, or without the right to grant on the resource                |
| A person keeps access after leaving                        | They had a **personal** assignment in addition to their group's                                     |

## Going further

- [Roles and permissions](/en/docs/data-platform/roles-and-permissions)
- [Secrets and libraries](/en/docs/data-platform/secrets-and-libraries)
- [Security and governance](/en/docs/data-platform/security)
