// SPDX-License-Identifier: Apache-2.0
/**
 * The tenants whose `/push` websocket is open. A separate module so that `queries.ts` can read it
 * without importing `push.ts` (which imports `queries.ts`).
 */
const live = new Set<string>();

export const isPushLive = (tenant: string): boolean => live.has(tenant);

/** Returns `true` if the state changed. */
export function setPushLive(tenant: string, value: boolean): boolean {
  const was = live.has(tenant);
  if (value) live.add(tenant);
  else live.delete(tenant);
  return was !== value;
}
