# ADR 0138 — A personal token opens one door, and carries no right

**Date**: 2026-12-25 · **Status**: proposed · **Scope**: `backend/app` (`iam`: `PersonalTokenManager`, table
`s_iam.personal_token`, `/me/tokens`, `/users/{id}/tokens`; `app/bridge`), console.

## Context

A protocol that only knows a user name and a password (a SQL client) cannot take a person through the browser sign-in.
The password of the account must not be given to such a program, and a service account is not the person: the rights and
the audit would be someone else's.

## Decision

A **personal token** `gp1.<organization>.<identifier>.<secret>`: 256 random bits, only their SHA-256 kept, compared in
constant time, shown once. The fixed prefix lets a secret scanner recognize it.

- **Scopes name the doors.** A closed list, today `lake:query`. A consumer asks for one scope
  (`PersonalTokenInputPort#authenticate`). The REST API is no door: the resolver of the bearer tokens refuses the prefix
  before looking at anything.
- **No right is stored.** Each use answers the identity of the owner; the rights are read by the usual access control at
  that moment. The identity never carries the platform administrator flag.
- **Each use checks the owner.** The token row is read from the database (no cache: a revocation holds at once on every
  replica), then the person in the organization, the same identity provider account as at the creation, the SCIM state,
  and the account and realm at the identity provider, cached 50 seconds. No answer, no access. An answer says until when
  it holds: the end of the token, or less than a minute after the account was checked. A consumer that remembers it asks
  again then, and delays a revocation by as long as it remembers.
- **Only a browser session creates one**, for itself. A platform administrator can do so in their own organization only.
- **The action log names the token.** A request made with one carries `azp = personal-token:<token id>`, as a request
  made with a key of the language model gateway carries `llm-key:<id>`: from a line of the log to the token to revoke.
  The id is not a secret, the owner's list returns it.
- **Off by default** (`graal.personal-tokens.enabled`): the routes answer 501 and nothing is accepted.

## Consequences

- One or two database reads per use, and one call to the identity provider per person and per 50 seconds. A consumer that
  authenticates at each statement pays it at each statement.
- Ending the sessions or changing the password of an account does not touch its tokens.
- A person removed from an external directory without SCIM keeps a working token until it expires: the platform is not
  told. The lifetime bound (90 days by default) is what limits it.
- A disabled account that is enabled again finds its tokens again.

## Rejected

- **A signed token (JWT)** that carries its rights: it could not be revoked without a list, and it would freeze rights.
- **A slow password hash**: the secret is 256 random bits, not a password a person chose.
- **A Keycloak offline token or application password**: it opens every door of the account.
