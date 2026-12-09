// SPDX-License-Identifier: Apache-2.0
/**
 * Les locataires dont le websocket `/push` est ouvert. Module à part pour que `queries.ts` le lise
 * sans importer `push.ts` (qui importe `queries.ts`).
 */
const live = new Set<string>();

export const isPushLive = (tenant: string): boolean => live.has(tenant);

/** Rend `true` si l'état a changé. */
export function setPushLive(tenant: string, value: boolean): boolean {
  const was = live.has(tenant);
  if (value) live.add(tenant);
  else live.delete(tenant);
  return was !== value;
}
