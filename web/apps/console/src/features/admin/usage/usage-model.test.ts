// SPDX-License-Identifier: Apache-2.0
import { describe, expect, it } from 'vitest';
import {
  aggregateUsages,
  asPeriod,
  costBuckets,
  costByType,
  costTotal,
  DEFAULT_PERIOD,
  formatMoney,
  MAX_DAILY_BARS,
  projectCostRows,
  utilizationLevel,
  formatRatio,
  formatHours,
  rangeOf,
  usageUnit,
} from './usage-model';

describe('usage et coûts — calculs', () => {
  it('période : 30, 90 ou 365 jours, 365 par défaut (comme le backend)', () => {
    expect(asPeriod('30')).toBe(30);
    expect(asPeriod(90)).toBe(90);
    expect(asPeriod('7')).toBe(DEFAULT_PERIOD);
    expect(asPeriod(undefined)).toBe(365);
  });

  it('fenêtre au jour près : la clé de cache ne bouge pas dans la journée', () => {
    const morning = rangeOf(30, new Date('2026-09-28T07:00:00Z'));
    const evening = rangeOf(30, new Date('2026-09-28T21:30:00Z'));
    expect(morning).toEqual(evening);
    expect(morning).toEqual({ from: '2026-08-29T00:00:00.000Z', to: '2026-09-28T23:59:59.000Z' });
  });

  it('total : `total` du contrat, sinon `amount` à plat (MonetaryAmount @JsonUnwrapped), EUR par défaut', () => {
    expect(costTotal({ total: 12.5 })).toEqual({ amount: 12.5, currency: 'EUR' });
    expect(costTotal({ amount: 3, currency: 'USD' })).toEqual({ amount: 3, currency: 'USD' });
    expect(costTotal(undefined)).toEqual({ amount: 0, currency: 'EUR' });
  });

  it('montant localisé ; une devise inconnue ne fait pas planter l’écran', () => {
    expect(formatMoney(1234.5, 'EUR', 'fr')).toMatch(/1\s?234,50\s?€/u);
    expect(formatMoney(2, 'EUR', 'en')).toBe('€2.00');
    expect(formatMoney(2, 'pas-une-devise', 'fr')).toBe('2.00 pas-une-devise');
  });

  it('barres : `period[i]` ↔ `budget[i]`, triées ; au-delà de 62 périodes, regroupées par semaine', () => {
    expect(costBuckets({ period: ['2026-09-02T00:00:00Z', '2026-09-01T00:00:00Z'], budget: [2, 1] })).toEqual(
      {
        unit: 'day',
        buckets: [
          { start: '2026-09-01T00:00:00Z', value: 1 },
          { start: '2026-09-02T00:00:00Z', value: 2 },
        ],
      },
    );
    const days = Array.from({ length: MAX_DAILY_BARS + 8 }, (_, index) =>
      new Date(Date.UTC(2026, 6, 1 + index)).toISOString(),
    );
    const weekly = costBuckets({ period: days, budget: days.map(() => 1) });
    expect(weekly.unit).toBe('week');
    // Chaque semaine commence un lundi (UTC) et la somme est conservée.
    expect(weekly.buckets.every((bucket) => new Date(bucket.start).getUTCDay() === 1)).toBe(true);
    expect(weekly.buckets.reduce((sum, bucket) => sum + bucket.value, 0)).toBe(days.length);
  });

  it('ventilation par type : ordre stable, sans les types à zéro', () => {
    expect(costByType({ by_type: { LOGS: 1, INSTANCE: 5, EGRESS: 0 } })).toEqual([
      { type: 'INSTANCE', amount: 5 },
      { type: 'LOGS', amount: 1 },
    ]);
  });

  it('consommation regroupée par type et référence, jobs distincts comptés', () => {
    const lines = aggregateUsages([
      {
        product_type: 'INSTANCE',
        product_reference: 'Standard_General_D4_v1',
        quantity: 120,
        created: '2026-09-01T00:00:00Z',
        dimensions: { job_id: 'job_a' },
      },
      {
        product_type: 'INSTANCE',
        product_reference: 'Standard_General_D4_v1',
        quantity: 60.5,
        created: '2026-09-02T00:00:00Z',
        dimensions: { job_id: 'job_b' },
      },
      { product_type: 'EGRESS', product_reference: 'egress', quantity: 2.4, created: '2026-09-02T00:00:00Z' },
    ]);
    expect(lines).toEqual([
      {
        key: 'INSTANCE:Standard_General_D4_v1',
        type: 'INSTANCE',
        reference: 'Standard_General_D4_v1',
        quantity: 180.5,
        unit: 'minutes',
        jobs: 2,
        last: '2026-09-02T00:00:00Z',
      },
      {
        key: 'EGRESS:egress',
        type: 'EGRESS',
        reference: 'egress',
        quantity: 2.4,
        unit: 'gigabytes',
        jobs: 0,
        last: '2026-09-02T00:00:00Z',
      },
    ]);
    expect(usageUnit('LOGS')).toBe('gigabytes');
    expect(usageUnit('SUPPORT')).toBe('units');
  });

  it('coûts par projet : nom résolu quand lisible, id brut sinon, ligne sans projet, non tarifé dédoublonné', () => {
    const rows = projectCostRows(
      [
        {
          project_id: 'prj_conso',
          amount: 12.5,
          currency: 'EUR',
          by_type: { LOGS: 1.5, INSTANCE: 11, EGRESS: 0 },
          unpriced: ['INSTANCE/Gpu_X', 'INSTANCE/Gpu_X', 'EGRESS/a'],
        },
        { project_id: 'prj_secret', amount: 3 },
        { amount: 1.25, by_type: { INSTANCE: 1.25 } },
      ],
      [{ id: 'prj_conso', name: 'conso-energie' }],
    );
    expect(rows.map((row) => [row.key, row.name, row.amount, row.currency])).toEqual([
      ['prj_conso', 'conso-energie', 12.5, 'EUR'],
      ['prj_secret', undefined, 3, 'EUR'],
      ['', undefined, 1.25, 'EUR'],
    ]);
    expect(rows[0]!.byType).toEqual([
      { type: 'INSTANCE', amount: 11 },
      { type: 'LOGS', amount: 1.5 },
    ]);
    expect(rows[0]!.unpriced).toEqual(['EGRESS/a', 'INSTANCE/Gpu_X']);
    expect(rows[2]!.projectId).toBeUndefined();
    expect(projectCostRows(undefined, undefined)).toEqual([]);
  });

  it('taux d’utilisation (ADR 0089) : absent sans alloué, null quand rien n’est mesuré, alerte douce sous 30 %', () => {
    const [measured, unmeasured, noInstance] = projectCostRows(
      [
        {
          project_id: 'a',
          amount: 1,
          cpu_allocated_core_hours: 120,
          cpu_used_core_hours: 18,
          cpu_utilization: 0.25,
          memory_allocated_gb_hours: 480,
          memory_used_gb_hours: 300,
          memory_utilization: 0.7,
          utilization_coverage: 0.6,
        },
        { project_id: 'b', amount: 1, cpu_allocated_core_hours: 4, utilization_coverage: 0 },
        { project_id: 'c', amount: 1, by_type: { EGRESS: 1 } },
      ],
      [],
    );
    expect(measured!.utilization).toEqual({
      cpu: 0.25,
      memory: 0.7,
      cpuAllocated: 120,
      cpuUsed: 18,
      memoryAllocated: 480,
      memoryUsed: 300,
      coverage: 0.6,
    });
    expect(unmeasured!.utilization?.cpu).toBeNull();
    expect(unmeasured!.utilization?.cpuUsed).toBeNull();
    expect(noInstance!.utilization).toBeUndefined();
    expect(utilizationLevel(0.25)).toBe('low');
    expect(utilizationLevel(0.3)).toBe('normal');
    expect(utilizationLevel(1.4)).toBe('normal');
    expect(utilizationLevel(null)).toBe('unknown');
    expect(formatRatio(0.3333, 'fr')).toMatch(/^33\s?%$/u);
    expect(formatHours(1.234, 'en')).toBe('1.23');
  });
});
