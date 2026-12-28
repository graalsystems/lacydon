# ADR 0143 — One gives only what one holds

**Date**: 2026-12-26 · **Status**: accepted · **Scope**: `backend/app` (iam: `RoleManager`, `SharingRights`),
`web/apps/console` (the messages of the refusals).

## Context

A custom role may carry `/<type>/grant`, `GET /permissions` answers that its holder may share, and
`POST /assignments` refused them: the check asked for `/<type>//grant`, which only a wildcard matches.
Accepting the permission as written would be worse: the holder of `/bucket/grant` could give themselves
`Bucket Owner`.

## Decision

1. **Wildcards over the type are unchanged.** The built-in owners and administrators, and the platform
   administrator, give and remove any role, with no new condition.
2. **A user who holds `/<type>/grant`**, on the resource or on what contains it, through a group or not,
   creates an assignment there when they hold, in the same place, every permission of the role. A wildcard of
   the role is covered by a wildcard at least as wide. A role with no permission is refused: what it will
   carry is not known.
3. **Time.** What they give ends no later than what they draw on: each permission of the role, and the right to
   share, counted with its latest end. A right without an end sets no limit.
4. **Removing** an assignment takes the same condition on its role, without the one on time. They list the
   assignments of the resource as any sharer does.
5. **Inert permissions are ignored.** Built-in roles carry permissions that nothing checks and that a custom
   role can not carry (`/job/inspect`, `/bucket/admin`…); without this, `/job/read` and `/job/grant` could not
   give `Job Reader`. The list is closed (`SharingRights.INERT`); a test fails when one of them is checked
   somewhere, or when a built-in role carries something unknown. Anything else is compared.
6. Applications and identities do not assign, as before.

The refusals are `403`: `SHARE_BEYOND_OWN_RIGHTS`, which names what is missing, and `SHARE_BEYOND_OWN_END`,
which gives the latest date.

## What it costs

- A check added on a permission listed as inert must take it off the list.
- The rule is applied when the assignment is written. A role whose permissions are changed afterwards, or a
  sharer who loses a right, does not undo what was given.
- The console offers every role and learns of a refusal from the answer.

## Set aside

- **Asking for `/<type>/grant` as written, with no other condition**: a right to share would be every right.
- **Comparing inert permissions too**: the holder of a custom role could give almost no built-in role.
- **Cutting the given right short when the sharer's ends**: the assignment would not say what was asked for.
