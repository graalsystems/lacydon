// SPDX-License-Identifier: Apache-2.0
import { describe, expect, it } from 'vitest';
import catalogCsv from '../../../../../backend/app/src/main/resources/db/changelog/data/graal/updates-0.5-data-instance_type.csv?raw';
import gpuChangelog from '../../../../../backend/app/src/main/resources/db/changelog/db.changelog-job-updates-1.16-run-instance-type-gpu.xml?raw';
import gridCsv from '../../../../../dev/billing/grille-saas.csv?raw';
import { decimalText, GRAAL_INSTANCE_TYPES, SAAS_GRID } from './pricing-db';
import { parseDecimal, perMinute, sameRatio } from '@/features/billing/pricing/pricing-model';

/** Les lignes `;` d'un CSV, commentaires `#` et en-tête retirés. */
const rowsOf = (csv: string) =>
  csv
    .split('\n')
    .map((row) => row.trim())
    .filter((row) => row && !row.startsWith('#'))
    .slice(1)
    .map((row) => row.split(';'));

describe('mocks de la page « Tarifs » : la VRAIE grille et le VRAI catalogue', () => {
  it('la grille du mock est `dev/billing/grille-saas.csv`, ligne pour ligne', () => {
    const csv = rowsOf(gridCsv).map(([type, reference, amount, currency, minute]) => [
      type,
      reference,
      amount,
      currency,
      minute,
    ]);
    expect(SAAS_GRID.map((row) => [...row])).toEqual(csv);
  });

  it('chaque prix mensuel ÷ 43 200 retombe EXACTEMENT sur la colonne price_per_minute du CSV', () => {
    for (const [, reference, amount, , minute] of SAAS_GRID) {
      expect(sameRatio(perMinute(parseDecimal(amount)!), parseDecimal(minute)!), reference).toBe(true);
    }
  });

  it('le catalogue du mock est celui du contexte graal (CSV) + les deux GPU du changelog 1.16', () => {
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
    // Tout type tarifé a sa taille : la page « Tarifs » n'affiche aucun « hors catalogue » sur ce catalogue.
    const known = new Set(GRAAL_INSTANCE_TYPES.map((type) => type.id));
    expect(SAAS_GRID.filter(([, reference]) => !known.has(reference))).toEqual([]);
  });

  it('les montants du mock sont des décimaux en chaîne, sans zéros de queue', () => {
    expect(decimalText(parseDecimal('20.7360')!)).toBe('20.736');
    expect(decimalText(parseDecimal('0')!)).toBe('0');
    expect(decimalText(parseDecimal('-0.5')!)).toBe('-0.5');
    expect(decimalText(perMinute(parseDecimal('36')!))).toBe('0.000833333333');
  });
});
