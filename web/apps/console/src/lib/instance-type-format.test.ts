// SPDX-License-Identifier: Apache-2.0
import { describe, expect, it } from 'vitest';
import {
  formatDataSize,
  formatGpus,
  instanceTypeOptionLabel,
  instanceTypeResources,
  parseDataSize,
} from './instance-type-format';

/** Intl puts non-breaking spaces (U+00A0, U+202F): brought back to the space for comparison. */
const plain = (value: string | undefined) => value?.replace(/\s/gu, ' ');

describe('instance type formatter (prod, 2026-10-30: "536870912B" displayed as is)', () => {
  it('reads all known size forms', () => {
    // `DataSizeSerializer`: `DataSize#toString()` = bytes suffixed with B — what /instance-types REALLY returns.
    expect(parseDataSize('536870912B')).toBe(512 * 1024 ** 2);
    expect(parseDataSize('536870912')).toBe(512 * 1024 ** 2);
    expect(parseDataSize(1024)).toBe(1024);
    // Spring units (CSV seed): binary, like `DataSize.parse`.
    expect(parseDataSize('512MB')).toBe(512 * 1024 ** 2);
    expect(parseDataSize('4GB')).toBe(4 * 1024 ** 3);
    // Kubernetes: `Gi` binary, `G` decimal.
    expect(parseDataSize('8Gi')).toBe(8 * 1024 ** 3);
    expect(parseDataSize('8G')).toBe(8e9);
    expect(parseDataSize('1,5TB')).toBe(1.5 * 1024 ** 4);
    expect(parseDataSize('beaucoup')).toBeUndefined();
    expect(parseDataSize(undefined)).toBeUndefined();
  });

  it('renders a readable size, according to the language', () => {
    expect(plain(formatDataSize('17179869184B', 'fr'))).toBe('16 Go');
    expect(plain(formatDataSize('17179869184B', 'en'))).toBe('16 GB');
    expect(plain(formatDataSize('68719476736B', 'fr'))).toBe('64 Go');
    expect(plain(formatDataSize('1099511627776B', 'fr'))).toBe('1 To');
    expect(plain(formatDataSize('1536MB', 'fr'))).toBe('1,5 Go');
    expect(formatDataSize(undefined, 'fr')).toBe('—');
    expect(formatDataSize('beaucoup', 'fr')).toBe('beaucoup');
  });

  it('GPU: count, then memory of each card; no GPU → nothing', () => {
    expect(plain(formatGpus({ gpus: 1, gpu_memory: '17179869184B' }, 'fr'))).toBe('1 GPU · 16 Go');
    expect(formatGpus({ gpus: 2 }, 'fr')).toBe('2 GPU');
    expect(formatGpus({ gpus: 0 }, 'fr')).toBeUndefined();
  });

  it('template and option label', () => {
    const g1 = { id: 'Standard_General_G1_v1', cpus: 2, memory: '8589934592B', gpus: 0 };
    expect(plain(instanceTypeResources(g1, 'fr'))).toBe('2 vCPU · 8 Go');
    expect(plain(instanceTypeResources({ cpus: 0.25, memory: '536870912B' }, 'fr'))).toBe(
      '0,25 vCPU · 512 Mo',
    );
    expect(plain(instanceTypeOptionLabel(g1, g1.id, 'en'))).toBe('Standard_General_G1_v1 — 2 vCPU · 8 GB');
    expect(instanceTypeOptionLabel(undefined, 'unknown', 'fr')).toBe('unknown');
  });
});
