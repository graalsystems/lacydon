// SPDX-License-Identifier: Apache-2.0
import { QueryClient, QueryClientProvider, useQueryClient } from '@tanstack/react-query';
import { useEffect, useState, type ReactNode } from 'react';

/**
 * Pour les formulaires qui portent une valeur secrète : valeur d'un secret, mot de passe initial,
 * `client_secret`. `ResourceForm` (pattern gelé) lance sa PROPRE mutation, dont les `variables` — les
 * valeurs saisies — resteraient dans le cache des mutations de l'application le temps du `gcTime`
 * par défaut (5 min) après la fermeture du formulaire. Nos mutations à nous portent déjà `gcTime: 0` ;
 * la sienne ne se règle pas de l'extérieur.
 *
 * Ici, les mutations de l'arbre vivent dans un cache À PART : `gcTime: 0`, et vidé au démontage.
 * Les REQUÊTES restent celles de l'application — même `QueryCache` (listes, options, permissions :
 * rien n'est rechargé), mêmes options par défaut. Prouvé par `ephemeral-mutations.test.tsx`.
 *
 * Correctif de fond signalé au propriétaire des patterns : une option `gcTime` (ou « formulaire
 * sensible ») sur la mutation de `ResourceForm`. Quand elle existera, ce fournisseur disparaîtra.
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
