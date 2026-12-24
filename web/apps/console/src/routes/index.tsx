// SPDX-License-Identifier: Apache-2.0
import { createFileRoute, redirect } from '@tanstack/react-router';
import { lookupDomain } from '@/auth/realm';
import { lastTenant } from '@/auth/session';

/**
 * Root: on a tenant's custom domain (F9.11), its organization; otherwise the last organization used if
 * the session is still there, otherwise /login. The application routes all live under /$tenant/… (the
 * tenant is always in the URL; the X-Tenant header is set by the mutator, never by hand).
 */
export const Route = createFileRoute('/')({
  beforeLoad: async () => {
    const domain = await lookupDomain(window.location.hostname);
    if (domain) throw redirect({ to: '/$tenant/overview', params: { tenant: domain.tenantId } });
    const last = lastTenant();
    if (last) throw redirect({ to: '/$tenant/overview', params: { tenant: last.tenantId } });
    throw redirect({ to: '/login' });
  },
});
