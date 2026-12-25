# ADR 0134 — A role assignment may have an end date; the database decides, at the moment of the read

**Date**: 2026-12-24 · **Status**: proposed · **Scope**: `backend/app` (iam, the MFA administrators and agent
ownership readers), the contract (`RoleAssignment.expires_at`), `web/apps/console` (access screens).

## Context

A role assignment lasted until somebody revoked it. Access given for an incident, a mission or a trial stayed
after its reason was gone. There is no cache of rights: every decision reads `s_iam.role_assignment`.

## Decision

1. **Column** `expires_at timestamptz null`. Null is permanent, so existing rows keep their meaning.
2. **One rule, one place**: the view `s_iam.active_role_assignment` (`expires_at is null or expires_at >
   statement_timestamp()`). Every decision reads the view; no job has to run for a right to stop.
   `ActiveRoleAssignmentGuardTest` lists the methods allowed to read the table (management of assignments,
   the sweep) and fails on any other. `statement_timestamp()` rather than `now()`, which is the start of the
   transaction.
3. **Contract**: `expires_at` in request and response, absent when permanent; `expired: true` on a row past
   its date. A date in the past or more than five years ahead is refused (`ASSIGNMENT_EXPIRY_INVALID`).
   Whoever may create the assignment may date it.
4. **Granting again replaces the end date** — longer, shorter or none — instead of `do nothing`. The request
   states what the caller wants the right to be; keeping the old date would answer 201 to a prolongation that
   did not happen, or keep a temporary right that was meant to become permanent. It gives nothing new to the
   caller: whoever may grant may also revoke and grant again. The write is a single upsert on the natural key,
   so concurrent grants leave one row. A grant without `expires_at` therefore makes a dated right permanent,
   including from a client that does not know the field.
5. **Expired rows** stay listed to whoever manages them, can be revoked, and are revived by a new grant. The
   leader deletes those expired for more than `graal.iam.assignments.expired-retention-days` (90; 0 keeps
   them). The lists of what a principal holds (`/me/roles`, `/users|groups|identities/{id}/roles`) leave them
   out.
6. **The last permanent administrator**: nothing protects the revocation of the last Tenant Administrator
   today, so the rule is narrow: an end date on an administrator assignment is refused
   (`ASSIGNMENT_LAST_ADMINISTRATOR`) unless another permanent one remains, held by a user or by a group with a
   member; an account locked, as the directory leaves it when somebody goes, counts for nobody. The check is
   made under an advisory lock of the tenant.
7. **What is derived from rights**:
   - two-factor list of the administrators, sent to the identity server on writes only: the leader sweep
     (`graal.iam.assignments.sweep-interval`, 1 min) applies it again when an administrator assignment ended;
   - Polaris roles: already recomputed from the RBAC by the reconciliation (`reconcile-interval`, 5 min) and on
     each token request.

## Consequences

- A right stops at its date for every new request. What was already issued from it lives out its own
  lifetime (access tokens, run credentials, storage keys, open sessions).
- The two-factor list follows within a sweep interval, Polaris roles within a reconciliation interval.
- The audit line of a grant does not carry the date (the log never reads request bodies); the assignment,
  read by its id, does, until it is granted again or purged.
- Not protected, as before this record: revoking the last permanent administrator, removing that user, or
  emptying that group, can leave a tenant with dated administrators only.

## What would change our mind

- A need to know the history of the end dates: it belongs to the audit log, as a field filled by the handler.
- A protection of the last administrator on revocation: it should then cover expiry and membership together.
