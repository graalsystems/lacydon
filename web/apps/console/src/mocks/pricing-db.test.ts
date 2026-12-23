// SPDX-License-Identifier: Apache-2.0
import { describe, expect, it } from 'vitest';
import catalogCsv from '../../../../../backend/app/src/main/resources/db/changelog/data/graal/updates-0.5-data-instance_type.csv?raw';
import gpuChangelog from '../../../../../backend/app/src/main/resources/db/changelog/db.changelog-job-updates-1.16-run-instance-type-gpu.xml?raw';
import gridCsv from '../../../../../dev/billing/saas-price-grid.csv?raw';
import { decimalText, GRAAL_INSTANCE_TYPES, SAAS_GRID } from './pricing-db';
import { parseDecimal, perMinute, sameRatio } from '@/features/billing/pricing/pricing-model';

/** The `;` lines of a CSV, `#` comments and header removed. */
const rowsOf = (csv: string) =>
  csv
    .split('\n')
    .map((row) => row.trim())
    .filter((row) => row && !row.startsWith('#'))
    .slice(1)
    .map((row) => row.split(';'));

describe('mocks of the "Pricing" page: the REAL price grid and the REAL catalog', () => {
  it('the mock grid is `dev/billing/saas-price-grid.csv`, line for line', () => {
    const csv = rowsOf(gridCsv).map(([type, reference, amount, currency, minute]) => [
      type,
      reference,
      amount,
      currency,
      minute,
    ]);
    expect(SAAS_GRID.map((row) => [...row])).toEqual(csv);
  });

  it('each monthly price ÷ 43,200 falls EXACTLY on the price_per_minute column of the CSV', () => {
    for (const [, reference, amount, , minute] of SAAS_GRID) {
      expect(sameRatio(perMinute(parseDecimal(amount)!), parseDecimal(minute)!), reference).toBe(true);
    }
  });

  it('the mock catalog is that of the graal context (CSV) + the two GPUs of changelog 1.16', () => {
    const csv = rowsOf(catalogCsv).map(([id, cpus, family, generation, gpus, , memory, storage]) => ({
      id,
      cpus: Number(cpus),
      family,
      generation: Number(generation),
      gpus: Number(gpus),
      memory,
      storage,
    }));
    const fromCsv = GRAAL_INSTANCE_TYPES.filter((type) => type.family !== 'gpu').map(
      ({ id, cpus, family, generation, gpus, memory, storage }) => ({
        id,
        cpus,
        family,
        generation,
        gpus,
        memory,
        storage,
      }),
    );
    expect(fromCsv).toEqual(csv);
    for (const gpu of GRAAL_INSTANCE_TYPES.filter((type) => type.family === 'gpu')) {
      expect(gpuChangelog).toContain(`<column name="id" value="${gpu.id}"/>`);
      expect(gpuChangelog).toContain(`<column name="gpus" valueNumeric="${gpu.gpus}"/>`);
      expect(gpuChangelog).toContain(`<column name="cpus" valueNumeric="${gpu.cpus}"/>`);
    }
    // Every priced type has its size: the "Pricing" page shows no "off-catalog" on this catalog.
    const known = new Set(GRAAL_INSTANCE_TYPES.map((type) => type.id));
    expect(SAAS_GRID.filter(([, reference]) => !known.has(reference))).toEqual([]);
  });

  it('the mock amounts are decimals as strings, without trailing zeros', () => {
    expect(decimalText(parseDecimal('20.7360')!)).toBe('20.736');
    expect(decimalText(parseDecimal('0')!)).toBe('0');
    expect(decimalText(parseDecimal('-0.5')!)).toBe('-0.5');
    expect(decimalText(perMinute(parseDecimal('36')!))).toBe('0.000833333333');
  });
});
