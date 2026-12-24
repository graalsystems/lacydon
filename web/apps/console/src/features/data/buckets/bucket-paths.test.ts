// SPDX-License-Identifier: Apache-2.0
import { describe, expect, it } from 'vitest';
import { formatBytes } from '../format';
import { breadcrumbOf, displayName, entryPath, normalizePrefix, parentOf } from './bucket-paths';

describe('explorer — S3 prefixes', () => {
  it('the root is empty; a folder ends with “/” and never starts with “/”', () => {
    expect(normalizePrefix('')).toBe('');
    expect(normalizePrefix('/')).toBe('');
    expect(normalizePrefix(undefined)).toBe('');
    expect(normalizePrefix('/raw/eco2mix')).toBe('raw/eco2mix/');
    expect(normalizePrefix('raw/')).toBe('raw/');
  });

  it('breadcrumb and parent folder', () => {
    expect(breadcrumbOf('raw/eco2mix/year=2024/')).toEqual([
      { label: 'raw', path: 'raw/' },
      { label: 'eco2mix', path: 'raw/eco2mix/' },
      { label: 'year=2024', path: 'raw/eco2mix/year=2024/' },
    ]);
    expect(breadcrumbOf('')).toEqual([]);
    expect(parentOf('raw/eco2mix/')).toBe('raw/');
    expect(parentOf('raw/')).toBe('');
  });

  it('displayed name and path of an entry, as `getChildren` returns it', () => {
    const directory = { directory: true, name: 'eco2mix/', path: 'raw/eco2mix/' };
    const file = {
      directory: false,
      name: 'part-0.zstd.parquet',
      path: 'raw/eco2mix/year=2024/part-0.zstd.parquet',
    };
    expect(displayName(directory)).toBe('eco2mix');
    expect(displayName(file)).toBe('part-0.zstd.parquet');
    expect(entryPath(file, 'raw/eco2mix/year=2024/')).toBe('raw/eco2mix/year=2024/part-0.zstd.parquet');
    // Without `path` (partial response), the current prefix and the name are enough.
    expect(entryPath({ name: 'a.csv' }, 'raw')).toBe('raw/a.csv');
  });
});

describe('size of an object', () => {
  // Intl separates number and unit with a non-breaking space (narrow in French): we normalize it.
  const plain = (value: string) => value.replace(/[\u00a0\u202f]/gu, ' ');

  it('the contract says string, the backend sends a number: both are read', () => {
    expect(plain(formatBytes(0, 'fr'))).toBe('0 o');
    expect(plain(formatBytes(2048, 'en'))).toBe('2 kB');
    expect(plain(formatBytes('40265318', 'en'))).toBe('38.4 MB');
    expect(plain(formatBytes(40_265_318, 'fr'))).toBe('38,4 Mo');
  });

  it('an unreadable value renders “—”, never NaN', () => {
    expect(formatBytes(undefined, 'fr')).toBe('—');
    expect(formatBytes('abc', 'fr')).toBe('—');
    expect(formatBytes(-1, 'fr')).toBe('—');
  });
});
