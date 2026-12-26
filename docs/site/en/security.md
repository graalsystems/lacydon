---
title: Security and governance
description: Per-project rights, AI agents under service accounts, secrets encrypted per tenant, audit, responsible disclosure.
---

This page describes the security and governance of **graal Data Platform**.

## Per-project rights (RBAC)

A project is the unit of rights, quotas and cost. Rights are given to users, to groups federated
from your directory and to service accounts, through assignments (see
[roles and permissions](/en/docs/data-platform/roles-and-permissions)). Roles and assignments are checked by
dedicated platform-side tests (`RbacIT`).

## AI agents (MCP)

The MCP server exposes read tools (list projects, jobs, the catalog, costs…) and write tools
(upload code, create, run and schedule a job). **No deletion tool is enabled by default.** Each
agent acts under a **service account** with limited rights, and every write action is notified
live in the console (the "Agents" feed).

The LLM that drives the agents remains your choice: tool results pass through it, which is a
setting to tune based on the sensitivity of your data. MCP is an open protocol, donated by Anthropic
to the Agentic AI Foundation, a fund of the Linux Foundation, on 09/12/2025
([Model Context Protocol blog](https://blog.modelcontextprotocol.io/posts/2025-12-09-mcp-joins-agentic-ai-foundation/),
accessed on 19/10/2026).

## Personal tokens

A personal token is a password a person creates in the console ("My tokens", on the preferences page) for the SQL
connection, where a browser sign-in cannot happen. It is **off by default**: the installation turns it on
(`api.personalTokens.enabled` in the chart, `GRAAL_PERSONAL_TOKENS_ENABLED`).

- The value is shown once. The platform keeps only its SHA-256 digest, so nobody can read it again.
- A token expires: 30 days by default, 90 at most (`api.personalTokens.maxLifetime`). One person holds 10 usable
  tokens at most (`api.personalTokens.maxPerUser`).
- A token carries no right of its own. At each use the platform reads the rights its owner has at that moment, and
  a token never gives platform administrator rights.
- Its owner and the organization administrators can revoke it. A new use is then refused. The SQL connection remembers
  a token that it has accepted for 30 seconds by default, one minute at most.
- A disabled or deleted account is refused within one minute. When the platform cannot ask the identity provider, it
  refuses.
- Only a person signed in through the browser creates one: not a service account, not another token.
- Creations and revocations are in the audit log, with the name of the token.

What a token does **not** do:

- It opens neither the console nor the REST API. Presented there, it is refused.
- Signing out, or changing your password, does not revoke it. Revoke it.
- A person removed only from an external directory that does not use SCIM provisioning keeps their account in the
  platform: their token works until it expires or is revoked.
- An account that is disabled and then enabled again finds its tokens usable again.

## A tenant's secrets

A tenant's secrets (credentials of its buckets, client secret of a graal Application) are
**encrypted in the database**, with AES-256-GCM, using a **key derived per tenant**: HKDF-SHA256
(RFC 5869) applied to an installation root key, with the tenant identifier as context. The stored
value carries the `enc:v2:` prefix (one data key per secret, sealed by the root); the plaintext exists in memory only, for the duration of one
call, and is returned only to a caller with read permission on the secret.

The root key is an environment variable of the platform, supplied by your secrets manager. It is
backed up like a database encryption key, and it **can be changed** without losing the secrets: the
old root stays readable while the platform reseals the data keys (see
[installation](/en/docs/data-platform/installation)).

## Audit

The audit log ties every action to its actor, **human or agent**: who, what, on which resource,
when. On top of it come the login history (Keycloak) and the run history. A job created by an agent
also carries its own origin labels (see [AI agents](/en/docs/data-platform/mcp)). The site's
[Governance](/en/platform/governance) page presents the whole picture.

## Qualified hosting providers

SecNumCloud and HDS qualify cloud offerings and hosting providers, not software. The Data Platform
is **deployable** with a SecNumCloud-qualified or HDS-certified hosting provider, or in your own
datacentre. Disk encryption, denial-of-service protection and threat detection belong to your
infrastructure and your hosting provider.

## Reporting a vulnerability

Responsible disclosure policy: see
[`/.well-known/security.txt`](/.well-known/security.txt) (RFC 9116).
