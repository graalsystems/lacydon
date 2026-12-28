// SPDX-License-Identifier: Apache-2.0
import { createFileRoute } from '@tanstack/react-router';
import { returnAddress } from '@/auth/return-to';
import { LoginPage } from '@/features/auth/login-page';

type LoginSearch = { tenant?: string; returnTo?: string | undefined };

export const Route = createFileRoute('/login')({
  validateSearch: (search: Record<string, unknown>): LoginSearch => ({
    ...(typeof search['tenant'] === 'string' ? { tenant: search['tenant'] } : {}),
    // Only an address of the console: anything else would be an open redirect. The key is always set,
    // because the router keeps the raw value of a key that is left out.
    returnTo: returnAddress(search['returnTo']),
  }),
  component: LoginRoute,
});

function LoginRoute() {
  const { tenant, returnTo } = Route.useSearch();
  return <LoginPage {...(tenant ? { defaultTenant: tenant } : {})} returnTo={returnTo ?? '/'} />;
}
