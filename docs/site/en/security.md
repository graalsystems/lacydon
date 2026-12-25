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
