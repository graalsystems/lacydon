// SPDX-License-Identifier: Apache-2.0
/**
 * Effective permissions of the current user on a resource.
 *
 * The contract exposes two operations (`permission` tag):
 *   - `findPermissions`  GET /permissions?resource_type&resource_id&principal_type&principal_id → string[]
 *   - `hasPermission`    GET /permissions?metadata&resource_type&resource_id&permission        → boolean
 * We use **the first one**: a single request per resource, cached by TanStack Query,
 * then all the screen's actions are decided in memory. `hasPermission` would require one
 * request per button (the legacy did that, through the `*hasPermission` directive).
 *
 * Policy, in order — it is what guarantees "no clickable action that will end in 403":
 *   1. no permission requested → allowed (nothing to check);
 *   2. outside `PermissionsProvider` → REFUSED (we fail closed, never open);
 *   3. check in progress → `pending`: `Can` hides or disables, never clickable;
 *   4. 501 `feature_disabled` on /permissions → ALLOWED and `unenforced: true`: the backend
 *      applies no RBAC, so it will never return 403. Graying out the whole console in this case
 *      would be wrong;
 *   5. any other error → refused (`failed: true`).
 */
import { useQuery } from '@tanstack/react-query';
import { createContext, useContext } from 'react';
import { permissionsQuery } from '@/api/queries';
import { isFeatureDisabled } from './errors';

/** Resource of the legacy RBAC model: `{ type: 'job', id: jobId }`, `{ type: 'project', id }`… */
export type ResourceRef = { type: string; id: string };

export type PermissionVerdict = {
  allowed: boolean;
  /** The answer is not yet known: the action must stay non-clickable. */
  pending: boolean;
  /** The backend applies no RBAC (501 `feature_disabled`): we do not hinder the screen. */
  unenforced: boolean;
  /** The check failed: refusal by default. */
  failed: boolean;
};

export type PermissionsContextValue = {
  tenantId: string;
  principalType: string;
  principalId: string | undefined;
  pending: boolean;
  failed: boolean;
};

export const PermissionsContext = createContext<PermissionsContextValue | null>(null);

const ALLOWED: PermissionVerdict = { allowed: true, pending: false, unenforced: false, failed: false };
const DENIED: PermissionVerdict = { allowed: false, pending: false, unenforced: false, failed: true };
const PENDING: PermissionVerdict = { allowed: false, pending: true, unenforced: false, failed: false };
const UNENFORCED: PermissionVerdict = { allowed: true, pending: false, unenforced: true, failed: false };

/**
 * Verdict for ONE permission on ONE resource. `permission` absent = nothing to check.
 * The hook is always called (React does not accept a conditional call): it is `enabled` that
 * decides whether there is a request.
 */
export function usePermission(
  permission: string | undefined,
  resource: ResourceRef | undefined,
): PermissionVerdict {
  return usePermissions(resource, Boolean(permission))(permission);
}

/**
 * The same for a list whose length a component does not know: the verdict of each permission on ONE
 * resource, from one request. `wanted` false: nothing to check, no request.
 */
export function usePermissions(
  resource: ResourceRef | undefined,
  wanted: boolean,
): (permission: string | undefined) => PermissionVerdict {
  const context = useContext(PermissionsContext);
  const enabled = Boolean(wanted && resource && context?.principalId);
  const query = useQuery({
    ...permissionsQuery(
      context?.tenantId ?? '',
      resource?.type ?? '',
      resource?.id ?? '',
      context?.principalType ?? 'user',
      context?.principalId ?? '',
    ),
    enabled,
    retry: false,
    staleTime: 60_000,
  });

  return (permission) => {
    if (!permission || !resource) return ALLOWED;
    if (!context) return DENIED;
    if (context.failed) return DENIED;
    if (context.pending || !context.principalId) return PENDING;
    if (query.isError) return isFeatureDisabled(query.error) ? UNENFORCED : DENIED;
    if (query.isPending) return PENDING;

    const allowed = matchesPermission(query.data ?? [], permission);
    return { allowed, pending: false, unenforced: false, failed: false };
  };
}

/**
 * The backend returns **patterns**, not exact strings. Measured on 2026-09-25 on graal-api:
 * `Tenant Administrator` → `["/*"]`, `Project Owner` on a project → `["/*","/job/*","/project/*"]`.
 * Without this rule, a user who has all permissions would see every action grayed out. Same
 * semantics as the legacy (`RoleManager`): equality, `*`, or prefix when the pattern ends with `/*`.
 */
export function matchesPermission(granted: readonly string[], permission: string): boolean {
  return granted.some(
    (pattern) =>
      pattern === '*' ||
      pattern === permission ||
      (pattern.endsWith('/*') && permission.startsWith(pattern.slice(0, -1))),
  );
}

/** What the API asks before an action, when one permission on one resource does not say it. */
export type PermissionRule = {
  permission: string;
  resource: ResourceRef;
  /** The API accepts this one instead: most often the same permission, held on the project. */
  or?: { permission: string; resource: ResourceRef } | undefined;
  /** A second permission the API asks for besides this one. */
  and?: { permission: string; resource: ResourceRef } | undefined;
};

/** Verdict of a rule: allowed only when every part of it is; no rule, nothing to check. */
export function useRule(rule: Partial<PermissionRule> | undefined): PermissionVerdict {
  const here = usePermission(rule?.permission, rule?.resource);
  const there = usePermission(rule?.or?.permission, rule?.or?.resource);
  const also = usePermission(rule?.and?.permission, rule?.and?.resource);

  const either = !rule?.or || here.allowed ? here : there.allowed || there.pending ? there : here;
  return either.allowed ? also : either;
}

/** Boolean shortcut, for a `disabled={…}` outside conditional JSX. */
export function useCan(permission: string | undefined, resource: ResourceRef | undefined): boolean {
  return usePermission(permission, resource).allowed;
}
