// SPDX-License-Identifier: Apache-2.0
import { useQuery } from '@tanstack/react-query';
import { useMemo, type ReactNode } from 'react';
import { currentUserQuery } from '@/api/queries';
import { PermissionsContext, type PermissionsContextValue } from './permissions';

/**
 * Provides the current principal (`GET /me`) to all the `Can` of the tree.
 * Mounted only once, in `ConsoleShell`: a porting screen never has to set it up.
 * Outside this provider, `Can` refuses everything — this is intended (fail closed).
 */
export function PermissionsProvider({ tenantId, children }: { tenantId: string; children: ReactNode }) {
  const me = useQuery(currentUserQuery(tenantId));

  const value = useMemo<PermissionsContextValue>(
    () => ({
      tenantId,
      principalType: 'user',
      principalId: me.data?.id,
      pending: me.isPending,
      // A switched-off `/me` (501) is not a verification failure: permissions will then also be
      // 501 and `usePermission` will switch to `unenforced`. So we only block on a real error.
      failed: me.isError && !isDisabled(me.error),
    }),
    [tenantId, me.data?.id, me.isPending, me.isError, me.error],
  );

  return <PermissionsContext.Provider value={value}>{children}</PermissionsContext.Provider>;
}

function isDisabled(error: unknown): boolean {
  return typeof error === 'object' && error !== null && 'status' in error && error.status === 501;
}
