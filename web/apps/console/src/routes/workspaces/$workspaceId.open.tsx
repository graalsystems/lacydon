// SPDX-License-Identifier: Apache-2.0
import { createFileRoute, redirect } from '@tanstack/react-router';
import { lookupDomain } from '@/auth/realm';
import { lastTenant } from '@/auth/session';

/**
 * `/workspaces/<id>/open`, WITHOUT a tenant (2026-11-08): this is where a workspace host sends a navigation
 * without a session (pasted URL, bookmark). graal-api cannot put the tenant in it — it does not read it without
 * authentication. So the tenant comes from here, as for the root: custom domain, otherwise the last organization
 * of the session; failing that, sign-in, which comes back here once the organization is chosen.
 */
export const Route = createFileRoute('/workspaces/$workspaceId/open')({
  beforeLoad: async ({ params, location }) => {
    const domain = await lookupDomain(window.location.hostname);
    const tenant = domain?.tenantId ?? lastTenant()?.tenantId;
    if (tenant)
      throw redirect({
        to: '/$tenant/workspaces/$workspaceId/open',
        params: { tenant, workspaceId: params.workspaceId },
        replace: true,
      });
    throw redirect({ to: '/login', search: { returnTo: location.pathname }, replace: true });
  },
});
