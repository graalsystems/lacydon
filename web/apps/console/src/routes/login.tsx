// SPDX-License-Identifier: Apache-2.0
import { createFileRoute } from '@tanstack/react-router';
import { returnAddress } from '@/auth/return-to';
import { LoginPage } from '@/features/auth/login-page';
import { searchText } from '@/lib/valid-search';

type LoginSearch = { tenant?: string | undefined; returnTo?: string | undefined };

export const Route = createFileRoute('/login')({
  validateSearch: (search: Record<string, unknown>): LoginSearch => ({
    // Both keys are always set: the router keeps the raw value of a key that is left out.
    tenant: searchText(search['tenant']) || undefined,
    // Only an address of the console: anything else would be an open redirect.
    returnTo: returnAddress(search['returnTo']),
  }),
  component: LoginRoute,
});

function LoginRoute() {
  const { tenant, returnTo } = Route.useSearch();
  return <LoginPage {...(tenant ? { defaultTenant: tenant } : {})} returnTo={returnTo ?? '/'} />;
}
