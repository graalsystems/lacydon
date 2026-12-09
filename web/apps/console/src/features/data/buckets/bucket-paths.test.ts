// SPDX-License-Identifier: Apache-2.0
import { describe, expect, it } from 'vitest';
import { formatBytes } from '../format';
import { breadcrumbOf, displayName, entryPath, normalizePrefix, parentOf } from './bucket-paths';

describe('explorateur — préfixes S3', () => {
  it('la racine est vide ; un dossier finit par « / » et ne commence jamais par « / »', () => {
    expect(normalizePrefix('')).toBe('');
    expect(normalizePrefix('/')).toBe('');
    expect(normalizePrefix(undefined)).toBe('');
    expect(normalizePrefix('/raw/eco2mix')).toBe('raw/eco2mix/');
    expect(normalizePrefix('raw/')).toBe('raw/');
  });

  it('fil d’Ariane et dossier parent', () => {
    expect(breadcrumbOf('raw/eco2mix/year=2024/')).toEqual([
      { label: 'raw', path: 'raw/' },
      { label: 'eco2mix', path: 'raw/eco2mix/' },
      { label: 'year=2024', path: 'raw/eco2mix/year=2024/' },
    ]);
    expect(breadcrumbOf('')).toEqual([]);
    expect(parentOf('raw/eco2mix/')).toBe('raw/');
    expect(parentOf('raw/')).toBe('');
  });

  it('nom affiché et chemin d’une entrée, telle que `getChildren` la rend', () => {
    const directory = { directory: true, name: 'eco2mix/', path: 'raw/eco2mix/' };
    const file = {
      directory: false,
      name: 'part-0.zstd.parquet',
      path: 'raw/eco2mix/year=2024/part-0.zstd.parquet',
    };
    expect(displayName(directory)).toBe('eco2mix');
    expect(displayName(file)).toBe('part-0.zstd.parquet');
    expect(entryPath(file, 'raw/eco2mix/year=2024/')).toBe('raw/eco2mix/year=2024/part-0.zstd.parquet');
    // Sans `path` (réponse partielle), le préfixe courant et le nom suffisent.
    expect(entryPath({ name: 'a.csv' }, 'raw')).toBe('raw/a.csv');
  });
});

describe('taille d’un objet', () => {
  // Intl sépare nombre et unité par une espace insécable (fine en français) : on la normalise.
  const plain = (value: string) => value.replace(/[\u00a0\u202f]/gu, ' ');

  it('le contrat dit chaîne, le backend émet un nombre : les deux sont lus', () => {
    expect(plain(formatBytes(0, 'fr'))).toBe('0 o');
    expect(plain(formatBytes(2048, 'en'))).toBe('2 kB');
    expect(plain(formatBytes('40265318', 'en'))).toBe('38.4 MB');
    expect(plain(formatBytes(40_265_318, 'fr'))).toBe('38,4 Mo');
  });

  it('une valeur illisible rend « — », jamais NaN', () => {
    expect(formatBytes(undefined, 'fr')).toBe('—');
    expect(formatBytes('abc', 'fr')).toBe('—');
    expect(formatBytes(-1, 'fr')).toBe('—');
  });
});
