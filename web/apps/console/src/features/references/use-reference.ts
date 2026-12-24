// SPDX-License-Identifier: Apache-2.0
import { skipToken, useQuery, type QueryKey, type UseQueryOptions } from '@tanstack/react-query';
import {
  referenceSources,
  type ReferenceKind,
  type ReferenceScope,
  type ReferenceSource,
  type Resolution,
} from './reference-kinds';

export type ReferenceOptions = {
  scope?: ReferenceScope;
  /**
   * `list` (default): the resource list first — a table of N rows fires only one
   * request. `one`: the detail first — a breadcrumb, whose page already reads that detail.
   */
  prefer?: 'list' | 'one';
};

export type ReferenceState =
  | { status: 'empty' }
  | { status: 'pending'; id: string }
  | { status: 'found'; id: string; name: string | undefined; href: string | undefined }
  /** `missing`: a complete list does not contain it (deleted, out of reach). */
  | { status: 'unresolved'; id: string; missing: boolean };

/** Three sources at most (a "principal": users, identities; a paginated list: list, detail). */
const SLOTS = 3;

type Slot = UseQueryOptions<unknown, Error, Resolution, QueryKey>;

const off = (slot: number): Slot => ({ queryKey: ['reference', 'off', slot], queryFn: skipToken });

type SlotResult = { enabled: boolean; settled: boolean; data: Resolution | undefined; failed: boolean };

/**
 * Resolves a `kind` + `id` reference to a name and an address, through the requests of the resource itself
 * (same cache keys as its screens: nothing is read twice). The sources are queried one
 * after another, the next only if the previous one did not find it; a COMPLETE list that does not
 * contain the object stops the search before the detail (which would end in 404).
 */
export function useReference(
  tenantId: string,
  kind: ReferenceKind,
  id: string | null | undefined,
  { scope = {}, prefer = 'list' }: ReferenceOptions = {},
): ReferenceState {
  // Without a tenant (design lab, fixtures): nothing to read, the fallback is shown.
  const sources: ReferenceSource[] =
    id && tenantId ? referenceSources(kind, tenantId, id, scope, prefer).slice(0, SLOTS) : [];

  const results: SlotResult[] = [];
  const optionsFor = (slot: number): Slot => {
    const source = sources[slot];
    if (!source) return off(slot);
    if (slot === 0) return source.options;
    const previous = results[slot - 1];
    if (!previous?.enabled || !previous.settled || previous.data?.state === 'found') return off(slot);
    // A complete list said "absent": the detail would find nothing more.
    if (previous.data?.state === 'missing' && source.via === 'one') return off(slot);
    return source.options;
  };
  const track = (
    slot: number,
    query: { isSuccess: boolean; isError: boolean; data: Resolution | undefined },
  ) => {
    const enabled = optionsFor(slot).queryFn !== skipToken;
    results[slot] = {
      enabled,
      settled: query.isSuccess || query.isError,
      data: query.data,
      failed: query.isError,
    };
  };

  // Fixed number of calls: the rules of hooks apply here too.
  const first = useQuery(optionsFor(0));
  track(0, first);
  const second = useQuery(optionsFor(1));
  track(1, second);
  const third = useQuery(optionsFor(2));
  track(2, third);

  if (!id) return { status: 'empty' };
  const used = results.filter((result) => result.enabled);
  const found = used.find((result) => result.data?.state === 'found')?.data;
  if (found?.state === 'found') return { status: 'found', id, name: found.name, href: found.href };
  if (used.some((result) => !result.settled)) return { status: 'pending', id };
  const missing =
    used.length > 0 && used.every((result) => !result.failed && result.data?.state === 'missing');
  return { status: 'unresolved', id, missing };
}

/** The name alone (for a translated sentence): `undefined` as long as it is not known. */
export function useReferenceName(
  tenantId: string,
  kind: ReferenceKind,
  id: string | null | undefined,
  options?: ReferenceOptions,
): string | undefined {
  const reference = useReference(tenantId, kind, id, options);
  return reference.status === 'found' ? reference.name : undefined;
}
