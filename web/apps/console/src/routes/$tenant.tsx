// SPDX-License-Identifier: Apache-2.0
import { createFileRoute, Outlet, redirect } from '@tanstack/react-router';
import { ensureSession } from '@/auth/auth-store';

/**
 * All application routes live under /$tenant/…: the tenant is in the URL, and it is what
 * chooses the Keycloak realm (one realm per tenant) then the mutator's X-Tenant header.
 *
 * `beforeLoad` runs before any rendering: it resolves tenant → realm (public lookup,
 * cached) and restores the session. No session → /login, keeping the whole address
 * (path, query and hash) to come back to it.
 */
export const Route = createFileRoute('/$tenant')({
  beforeLoad: async ({ params, location }) => {
    const session = await ensureSession(params.tenant);
    if (!session) {
      throw redirect({
        to: '/login',
        search: { tenant: params.tenant, returnTo: location.href },
        replace: true,
      });
    }
    return { session };
  },
  component: () => <Outlet />,
});
