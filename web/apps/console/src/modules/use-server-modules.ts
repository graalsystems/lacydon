// SPDX-License-Identifier: Apache-2.0
import { useQuery } from '@tanstack/react-query';
import { platformModulesQuery } from '@/api/queries';
import { modules } from './registry';

/**
 * What the SERVER has loaded (`GET /modules`): a console built with a module may talk to a server
 * without it. A console built without any module never asks.
 */
export function useServerModules(tenantId: string) {
  const query = useQuery({ ...platformModulesQuery(tenantId), enabled: modules.length > 0 });
  const offers = (moduleId: string, feature: string): boolean =>
    query.data?.modules.some((module) => module.id === moduleId && module.features.includes(feature)) ??
    false;
  return { offers, isPending: query.isPending, error: query.data ? null : query.error };
}
