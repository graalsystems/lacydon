// SPDX-License-Identifier: Apache-2.0
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { render } from '@testing-library/react';
import type { ReactElement, ReactNode } from 'react';
import { I18nextProvider } from 'react-i18next';
import { vi } from 'vitest';
import type { ContractUser } from '@/api/contract';
import { currentUserQuery, permissionsQuery } from '@/api/queries';
import i18n from '@/i18n';
import { TooltipProvider } from '@/components/ui/tooltip';

/** The query cache of a test: no retry, nothing survives the screen. */
export function createTestQueryClient(): QueryClient {
  return new QueryClient({
    defaultOptions: { queries: { retry: false, gcTime: 0 }, mutations: { retry: false } },
  });
}

/**
 * Fills `/me` and the principal's permissions on ONE resource: `Can` (and `usePermission`) return
 * their verdict on the first render, instead of waiting for the `/me` → `/permissions` chain against
 * the clock deadline of a `waitFor`. A test that exercises THAT loading (`can.test.tsx`) does not
 * use it.
 */
export function seedPermissions(
  client: QueryClient,
  {
    tenantId,
    resource,
    granted,
    userId = 'usr_camille',
  }: { tenantId: string; resource: { type: string; id: string }; granted: string[]; userId?: string },
): QueryClient {
  client.setQueryData(currentUserQuery(tenantId).queryKey, { id: userId } as ContractUser);
  client.setQueryData(
    permissionsQuery(tenantId, resource.type, resource.id, 'user', userId).queryKey,
    granted,
  );
  return client;
}

/**
 * Minimal providers for a screen: i18n, query cache, tooltips. No router.
 *
 * `client` lets you pass an ALREADY filled cache (`setQueryData`): the screen is then in its
 * loaded state on the first render, without waiting for a chain of queries against a clock
 * deadline (`waitFor`, 1 s) that a loaded CI exceeds.
 */
export function renderWithProviders(ui: ReactElement, { client = createTestQueryClient() } = {}) {
  const wrapper = ({ children }: { children: ReactNode }) => (
    <I18nextProvider i18n={i18n}>
      <QueryClientProvider client={client}>
        <TooltipProvider>{children}</TooltipProvider>
      </QueryClientProvider>
    </I18nextProvider>
  );
  return { ...render(ui, { wrapper }), client };
}

export type FetchRoute = { match: RegExp; status?: number; body: unknown; contentType?: string };

/**
 * Replaces `fetch` with a route table. The patterns go through `@graal/api`, which reads the
 * `Content-Type`: the contract's error responses therefore keep a JSON body.
 */
export function stubFetch(routes: FetchRoute[]): void {
  vi.stubGlobal(
    'fetch',
    vi.fn(async (input: RequestInfo | URL) => {
      const url = String(input);
      const route = routes.find((candidate) => candidate.match.test(url));
      if (!route) return new Response('{}', { status: 404, headers: { 'Content-Type': 'application/json' } });
      return new Response(JSON.stringify(route.body), {
        status: route.status ?? 200,
        headers: { 'Content-Type': route.contentType ?? 'application/json' },
      });
    }),
  );
}
