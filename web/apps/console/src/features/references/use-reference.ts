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
   * `list` (défaut) : la liste de la ressource d'abord — un tableau de N lignes ne lance qu'une
   * requête. `one` : le détail d'abord — un fil d'Ariane, dont la page lit déjà ce détail.
   */
  prefer?: 'list' | 'one';
};

export type ReferenceState =
  | { status: 'empty' }
  | { status: 'pending'; id: string }
  | { status: 'found'; id: string; name: string | undefined; href: string | undefined }
  /** `missing` : une liste complète ne la contient pas (supprimée, hors de portée). */
  | { status: 'unresolved'; id: string; missing: boolean };

/** Trois sources au plus (un « principal » : utilisateurs, identités ; une liste paginée : liste, détail). */
const SLOTS = 3;

type Slot = UseQueryOptions<unknown, Error, Resolution, QueryKey>;

const off = (slot: number): Slot => ({ queryKey: ['reference', 'off', slot], queryFn: skipToken });

type SlotResult = { enabled: boolean; settled: boolean; data: Resolution | undefined; failed: boolean };

/**
 * Résout une référence `kind` + `id` en nom et en adresse, par les requêtes de la ressource elle-même
 * (mêmes clés de cache que ses écrans : rien n'est lu deux fois). Les sources sont interrogées l'une
 * après l'autre, la suivante seulement si la précédente n'a pas trouvé ; une liste COMPLÈTE qui ne
 * contient pas l'objet arrête la recherche avant le détail (qui finirait en 404).
 */
export function useReference(
  tenantId: string,
  kind: ReferenceKind,
  id: string | null | undefined,
  { scope = {}, prefer = 'list' }: ReferenceOptions = {},
): ReferenceState {
  // Sans tenant (design lab, fixtures) : rien à lire, le repli s'affiche.
  const sources: ReferenceSource[] =
    id && tenantId ? referenceSources(kind, tenantId, id, scope, prefer).slice(0, SLOTS) : [];

  const results: SlotResult[] = [];
  const optionsFor = (slot: number): Slot => {
    const source = sources[slot];
    if (!source) return off(slot);
    if (slot === 0) return source.options;
    const previous = results[slot - 1];
    if (!previous?.enabled || !previous.settled || previous.data?.state === 'found') return off(slot);
    // Une liste complète a dit « absent » : le détail ne trouverait rien de plus.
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

  // Nombre fixe d'appels : les règles des hooks valent aussi ici.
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

/** Le nom seul (pour une phrase traduite) : `undefined` tant qu'il n'est pas connu. */
export function useReferenceName(
  tenantId: string,
  kind: ReferenceKind,
  id: string | null | undefined,
  options?: ReferenceOptions,
): string | undefined {
  const reference = useReference(tenantId, kind, id, options);
  return reference.status === 'found' ? reference.name : undefined;
}
