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

/** Le cache de requêtes d'un test : pas de nouvel essai, rien ne survit à l'écran. */
export function createTestQueryClient(): QueryClient {
  return new QueryClient({
    defaultOptions: { queries: { retry: false, gcTime: 0 }, mutations: { retry: false } },
  });
}

/**
 * Remplit `/me` et les droits du principal sur UNE ressource : `Can` (et `usePermission`) rendent
 * leur verdict dès le premier rendu, au lieu d'attendre la chaîne `/me` → `/permissions` contre
 * l'échéance d'horloge d'un `waitFor`. Un test qui éprouve CE chargement (`can.test.tsx`) ne s'en
 * sert pas.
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
 * Fournisseurs minimaux d'un écran : i18n, cache de requêtes, infobulles. Pas de routeur.
 *
 * `client` permet de passer un cache DÉJÀ rempli (`setQueryData`) : l'écran est alors dans son
 * état chargé dès le premier rendu, sans attendre une chaîne de requêtes contre une échéance
 * d'horloge (`waitFor`, 1 s) qu'une CI chargée dépasse.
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
 * Remplace `fetch` par une table de routes. Les patterns passent par `@graal/api`, qui lit le
 * `Content-Type` : les réponses d'erreur du contrat gardent donc un corps JSON.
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
