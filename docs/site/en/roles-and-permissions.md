---
title: Roles and permissions
description: How rights are built, whom you give them to, how you take them back, and how to give your rights to an agent or a script.
---

The model holds in three objects: a **permission** is an elementary right, a **role** groups
several of them, an **assignment** links a role to a holder on a resource.

## Permissions

A permission is written `<resource>/<action>`:

```
project/create   project/read
bucket/read      bucket/edit
run/create       run/cancel
catalog/read
experiment/create  experiment/read  experiment/edit
```

They are **elementary and non-negotiable**: this is what the API checks, call by call. A role that
does not contain `run/create` does not start runs, whatever its name.

`run/cancel` cancels a run of a job or of a workflow and changes nothing else of it.

Starting a run also takes `infrastructure/read` on the infrastructure it goes to. Following a run, reading
its log and cancelling it do not: a role on the project is enough. The same goes for a workspace, a model
endpoint, a stream, a warehouse and a managed store: creating, starting or resizing one asks for its
infrastructure; seeing its state, reading its log, stopping it and deleting it do not.

## Roles

A role is a named set of permissions. Those of a typical installation:

| Role                   | What it allows, in one sentence                                                  |
| ---------------------- | -------------------------------------------------------------------------------- |
| `Tenant Administrator` | Administer the tenant: users, groups, roles, assignments, identity providers     |
| `Project Owner`        | Everything on **their** project: jobs, runs, buckets, secrets, project members   |
| `Project Reader`       | Read **their** project without changing anything — the role you grant by default |
| `Bucket Reader`        | Read the files of a bucket, with no right over the rest of the project           |

The exact catalogue depends on your installation: `GET /roles` is authoritative, not this table.

A role given on a project also counts for what the project contains. `GET /permissions`, asked about
yourself for a job or a workflow, lists what your project roles let you do on it, so the screens offer
it. Sharing one job or one workflow is not part of it: that right is looked for on the object itself or
on the organization.

The paginated lists of jobs, workflows, workspaces, endpoints, experiments, warehouses, streams,
devices, enrollments and bridges hold what you may read, newest first, and their total counts those
rows only: a role on a single job puts that job on the first page.

A role given on one job or one workflow, with the right to edit it, is enough to save it. Two cases ask
for more: a secret or a data connection of the project added to a job takes `project/read`, and the steps
of a workflow must be ones you may run yourself (`run/create` on each job they start, for example).

### Custom roles

A tenant administrator can add roles to the built-in ones, from the **Roles** screen or with
`POST /roles` and a `permissions` list; `PUT /roles/<id>/permissions` replaces the list, and the
holders' rights change at once. `GET /permissions/catalog` lists what a role may carry. Three rules:

- an author gives only permissions they hold on the tenant themselves;
- wildcards, the administration of the tenant, group membership and identity providers, and what
  is reserved to the platform administrator are not offered;
- built-in roles are read-only.

A role held by a group applies to each of its members.

## Holders: three kinds, one model

| Holder                     | What it is                                                                  | When to use it                                                                  |
| -------------------------- | --------------------------------------------------------------------------- | ------------------------------------------------------------------------------- |
| **User**                   | A person                                                                    | The common case                                                                 |
| **Group**                  | A set of people, often federated from your directory                        | A data team of 3 to 15: it is the only workable way not to name them one by one |
| **Identity / application** | A non-human holder: the identity jobs run as, an AI agent's service account | Anything that is not somebody                                                   |

**The point that matters**: an AI agent is not a separate category. It carries the rights it was
granted, subject to the same checks, and is revoked like a user.

## Granting a right

```bash
curl -s -X POST "$GRAAL_API/assignments" \
  -H "Authorization: Bearer $TOKEN" -H "X-Tenant: $TENANT" \
  -H 'Content-Type: application/vnd.graal.systems.v1.assignment+json' \
  -d '{"role_id":"<role>","principal_type":"group","principal_id":"<holder>",
       "resource_type":"project","resource_id":"<resource>"}'
```

All five fields are required (otherwise `400 MISSING_PARAMETER`, naming the missing field):

| Field            | Values                                                                                           |
| ---------------- | ------------------------------------------------------------------------------------------------ |
| `principal_type` | `user` (a person), `group` (a group), `client` (a run identity or an application)                |
| `resource_type`  | `tenant`, `project`, `job`, `workflow`, `bucket`, `secret`, `infrastructure`, `workspace`, `datawarehouse`… |
| `role_id`        | the id of a role from `GET /roles`                                                               |

A common case: a project's run identity reads catalog tables by name with the `Catalog Reader` role
(or `Catalog Contributor` to write them) on the **tenant** (`"resource_type":"tenant"`), and a
secret with `Secret Reader` on that secret.

:::caution[An assignment is made with a person's account]
The API refuses an assignment made by an application (a machine token: a script's, Terraform's or
an agent's). A person who holds the right to grant on the resource makes it.
:::

In the console this is the **Roles and assignments** screen, and revoking is a button on the
assignment's row.

A person whose right to share is `/<type>/grant`, carried by a custom role, gives and removes only
roles whose permissions they all hold on that resource (otherwise `403 SHARE_BEYOND_OWN_RIGHTS`,
which names what is missing). What they give ends no later than what they draw it from, the right to
share included (`403 SHARE_BEYOND_OWN_END`, with the latest date). A wildcard over the type, as the
built-in owners and administrators carry, shares as it always has.

## Who may act as an identity

Naming an identity on a job, stream, workflow, data warehouse or YARN bridge takes `Identity User` on that identity, and
`Tenant Administrator` on top when the identity holds it. Whoever may then edit a workload that carries an identity acts
as it: give no service identity the `Tenant Administrator` role.

## Taking it back

**You revoke an assignment, never a role.** Deleting a role to take a right away from one person
takes it away from everybody; that is the classic mistake.

```bash
curl -s -X DELETE "$GRAAL_API/assignments/<id>" \
  -H "Authorization: Bearer $TOKEN" -H "X-Tenant: $TENANT"
```

## A right that ends on its own

An assignment can carry an end date: `expires_at` on `POST /assignments`, or the **Until** field of the
console. From that instant it grants nothing. It stays listed, marked as expired, for whoever manages
it, and is deleted 90 days later by default. Granting the same role again replaces the date, and a
grant without `expires_at` makes it permanent. The organisation keeps at least one administrator
without an end date. What was issued before the date (tokens, run credentials, open sessions) lasts
its own lifetime.

## Giving rights to an agent or a script

1. Create an **application** (`POST /applications`) — it carries machine credentials.
2. Assign it the roles it needs, **on the relevant projects only**.
3. Use its credentials, never yours.

A script running with a person's token stops working the day that person leaves, and meanwhile
grants itself all of that person's rights. That is true everywhere; here, there is an object made
for it.

This is also how the agents of graal Agentic Platform operate graal Data Platform: under a service
account limited to one project (see [The two products](/en/docs/products)).

## What the audit log records

Every assignment placed or revoked, like every action taken with the rights it grants, is
attributed to its actor, human or agent, in the audit log (see
[security and governance](/en/docs/data-platform/security)).

## Go further

- [Secure a project](/en/docs/data-platform/guides/secure-project) — groups, minimal identity, secrets, revocation and audit, step by step
- [Security and governance](/en/docs/data-platform/security)
- [AI agents (MCP)](/en/docs/data-platform/mcp) — an agent's rights, and its guard rails
- [Concepts and vocabulary](/en/docs/data-platform/concepts)
