// SPDX-License-Identifier: Apache-2.0
import { QueryClient, QueryClientProvider, useQueryClient } from '@tanstack/react-query';
import { useEffect, useState, type ReactNode } from 'react';

/**
 * For forms that carry a secret value: value of a secret, initial password,
 * `client_secret`. `ResourceForm` (frozen pattern) launches its OWN mutation, whose `variables` — the
 * typed values — would stay in the application's mutation cache for the default `gcTime`
 * (5 min) after the form closes. Our own mutations already carry `gcTime: 0`;
 * its one cannot be set from outside.
 *
 * Here, the tree's mutations live in a SEPARATE cache: `gcTime: 0`, and emptied on unmount.
 * QUERIES remain those of the application — same `QueryCache` (lists, options, permissions:
 * nothing is reloaded), same default options. Proven by `ephemeral-mutations.test.tsx`.
 *
 * Root fix reported to the owner of the patterns: a `gcTime` option (or "sensitive
 * form") on the `ResourceForm` mutation. When it exists, this provider will disappear.
 */
export function EphemeralMutations({ children }: { children: ReactNode }) {
  const parent = useQueryClient();
  const [client] = useState(() => {
    const defaults = parent.getDefaultOptions();
    return new QueryClient({
      queryCache: parent.getQueryCache(),
      defaultOptions: { ...defaults, mutations: { ...defaults.mutations, gcTime: 0 } },
    });
  });
  useEffect(() => () => client.getMutationCache().clear(), [client]);
  return <QueryClientProvider client={client}>{children}</QueryClientProvider>;
}
