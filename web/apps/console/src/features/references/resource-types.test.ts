// SPDX-License-Identifier: Apache-2.0
import { describe, expect, it } from 'vitest';
import contract from '../../../../../packages/api/contract/merged.yaml?raw';
import { resourceTypesEn } from '@/i18n/locales/resource-types.en';
import { resourceTypesFr } from '@/i18n/locales/resource-types.fr';
import { resourceTypeKey, resourceTypeLabel } from './resource-type-label';

const singular = (segment: string) => {
  const word = segment.toLowerCase();
  if (word.endsWith('ies') && word.length > 3) return `${word.slice(0, -3)}y`;
  return word.endsWith('s') && word.length > 1 ? word.slice(0, -1) : word;
};

/** The type the server writes on the line of a route: the naming rule of its audit log (`AuditRoutes`). */
function typeOf(path: string): string {
  const segments = path.split('?')[0]!.split('#')[0]!.split('/').filter(Boolean);
  const variable = (segment: string | undefined) => segment?.startsWith('{') ?? false;
  const last = segments.at(-1)!;
  if (variable(last)) return singular(segments.at(-2) ?? 'unknown');
  if (last.endsWith('s') || segments.length === 1 || !variable(segments.at(-2))) return singular(last);
  return singular(segments.at(-3) ?? 'unknown');
}

const paths = contract
  .slice(contract.indexOf('\npaths:'), contract.indexOf('\ncomponents:'))
  .split('\n')
  .flatMap((line) => /^ {2}['"]?(\/[^'":]*)['"]?:\s*$/u.exec(line)?.[1] ?? []);

describe('resource types of the audit log', () => {
  it('has a label, in both languages, for every type a route of the contract can write', () => {
    const types = [...new Set(paths.map(typeOf))];
    expect(types).toEqual(expect.arrayContaining(['follower', 'stat', 'query', 'job']));
    const unlabelled = types.filter((type) => !(resourceTypeKey(type) in resourceTypesFr));
    expect(unlabelled).toEqual([]);
    expect(Object.keys(resourceTypesEn)).toEqual(Object.keys(resourceTypesFr));
  });

  it('keeps a type nobody has labelled readable', () => {
    const t = ((key: string) => key) as never;
    expect(resourceTypeLabel(t, 'follower')).toBe('resourceTypes.follower');
    expect(resourceTypeLabel(t, 'data-product')).toBe('Data product');
  });
});
