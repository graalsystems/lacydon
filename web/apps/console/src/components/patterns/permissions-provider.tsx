// SPDX-License-Identifier: Apache-2.0
import { useQuery } from '@tanstack/react-query';
import { useMemo, type ReactNode } from 'react';
import { currentUserQuery } from '@/api/queries';
import { PermissionsContext, type PermissionsContextValue } from './permissions';

/**
 * Fournit le principal courant (`GET /me`) à tous les `Can` de l'arbre.
 * Monté une seule fois, dans `ConsoleShell` : un écran de portage n'a jamais à le poser.
 * Hors de ce fournisseur, `Can` refuse tout — c'est voulu (échouer fermé).
 */
export function PermissionsProvider({ tenantId, children }: { tenantId: string; children: ReactNode }) {
  const me = useQuery(currentUserQuery(tenantId));

  const value = useMemo<PermissionsContextValue>(
    () => ({
      tenantId,
      principalType: 'user',
      principalId: me.data?.id,
      pending: me.isPending,
      // `/me` coupé (501) n'est pas un échec de vérification : les droits seront alors eux aussi
      // en 501 et `usePermission` basculera en `unenforced`. On ne bloque donc que sur une vraie erreur.
      failed: me.isError && !isDisabled(me.error),
    }),
    [tenantId, me.data?.id, me.isPending, me.isError, me.error],
  );

  return <PermissionsContext.Provider value={value}>{children}</PermissionsContext.Provider>;
}

function isDisabled(error: unknown): boolean {
  return typeof error === 'object' && error !== null && 'status' in error && error.status === 501;
}
