// SPDX-License-Identifier: Apache-2.0
import { describe, expect, it } from 'vitest';
import { estimate, GRAAL_INSTANCE_TYPES, PRICES } from '@/mocks/pricing-db';
import {
  billedMinutes,
  chargeCost,
  chargePerMinute,
  estimationView,
  formatAmount,
  formatMemory,
  MINUTES_IN_MONTH,
  otherPrices,
  parseDecimal,
  perHour,
  perMinute,
  pricingRows,
  quantityOf,
  roundRatio,
  sameRatio,
  toEstimationRequest,
  toNumber,
  type ChargeLine,
  type Ratio,
} from './pricing-model';

const dec = (text: string): Ratio => parseDecimal(text)!;
const line = (reference: string, instances: number, minutes: number, id = 'l1'): ChargeLine => ({
  id,
  reference,
  instances,
  minutes,
});

describe('per-minute rates (ADR 0089) — the invoice rule', () => {
  it('43,200 minutes per month: the backend constant (30 × 24 × 60)', () => {
    expect(MINUTES_IN_MONTH).toBe(30 * 24 * 60);
  });

  it('reads a BigDecimal as a JSON number, a string or exponential notation — exactly', () => {
    expect(sameRatio(dec('69.12'), { n: 6912n, d: 100n })).toBe(true);
    expect(sameRatio(parseDecimal(0.0016)!, dec('0.0016'))).toBe(true);
    expect(sameRatio(dec('2E-4'), dec('0.0002'))).toBe(true);
    expect(sameRatio(dec('-1.5'), { n: -3n, d: 2n })).toBe(true);
    expect(parseDecimal('abc')).toBeNull();
    expect(parseDecimal(undefined)).toBeNull();
    expect(parseDecimal(Number.NaN)).toBeNull();
  });

  it('price of a minute = monthly ÷ 43,200, without float error: each price list line lands back on the CSV column', () => {
    // In floating point, 69.12 / 43200 = 0.0016000000000000003.
    expect(sameRatio(perMinute(dec('69.12')), dec('0.0016'))).toBe(true);
    for (const price of PRICES) {
      const minute = perMinute(dec(String(price.amount?.amount)));
      // The list's monthly price is exactly minute price × 43,200: the quotient is finite, with 4 decimals.
      expect(sameRatio(roundRatio(minute, 4), minute), price.product_reference).toBe(true);
    }
    expect(sameRatio(perHour(dec('95.04')), dec('0.132'))).toBe(true);
  });

  it('STARTED minutes: 2.1 min count as 3; nothing negative; a quantity = minutes × instances', () => {
    expect(billedMinutes(2.1)).toBe(3);
    expect(billedMinutes(60)).toBe(60);
    expect(billedMinutes(0)).toBe(0);
    expect(billedMinutes(-5)).toBe(0);
    expect(quantityOf(line('x', 3, 90))).toBe(270);
    expect(quantityOf(line('x', 2.7, 10))).toBe(20);
  });

  it('cost of a workload = minute price × minutes × instances (C1: 2 instances × 90 min = 180 × €0.0016 = €0.288)', () => {
    const charge = line('Standard_Compute_C1_v1', 2, 90);
    expect(sameRatio(chargeCost(dec('69.12'), charge), dec('0.288'))).toBe(true);
    expect(sameRatio(chargePerMinute(dec('69.12'), charge), dec('0.0032'))).toBe(true);
  });

  it('the estimate request: one INSTANCE request per complete workload, quantity = started minutes × instances', () => {
    const priced = new Set(['Standard_Compute_C1_v1']);
    expect(
      toEstimationRequest(
        [
          line('Standard_Compute_C1_v1', 2, 89.5, 'a'),
          line('', 1, 60, 'b'),
          line('Standard_Compute_C1_v1', 0, 60, 'c'),
        ],
        priced,
      ),
    ).toEqual({
      requests: [
        { name: 'a', product_type: 'INSTANCE', product_reference: 'Standard_Compute_C1_v1', quantity: 180 },
      ],
    });
  });

  it('the estimate (same calculation as CostManager) equals the invoice formula, workload by workload and in total', () => {
    const rows = pricingRows(PRICES, GRAAL_INSTANCE_TYPES);
    const lines = [
      line('Standard_Compute_C1_v1', 2, 90, 'a'),
      line('Standard_GPU_N1_v1', 1, 1440, 'b'),
      line('Standard_Development_D0_v1', 3, 7, 'c'),
    ];
    const priced = new Set(rows.map((row) => row.reference));
    const view = estimationView(estimate(toEstimationRequest(lines, priced)), lines, rows)!;
    expect(view.mismatch).toBe(false);
    // 0,288 + 1 440 × 0,0144 = 20,736 + 21 × 0,0002 = 0,0042 → 21,0282 €
    expect(sameRatio(view.byLine.get('a')!, dec('0.288'))).toBe(true);
    expect(sameRatio(view.byLine.get('b')!, dec('20.736'))).toBe(true);
    expect(sameRatio(view.byLine.get('c')!, dec('0.0042'))).toBe(true);
    expect(sameRatio(view.total, dec('21.0282'))).toBe(true);
    expect(view.currency).toBe('EUR');
  });

  it('an estimate that does not match the displayed price list is flagged (price list changed since loading)', () => {
    const rows = pricingRows(PRICES, GRAAL_INSTANCE_TYPES);
    const lines = [line('Standard_Compute_C1_v1', 2, 90, 'a')];
    const view = estimationView(
      {
        amount: 0.3,
        currency: 'EUR',
        requests: [
          {
            name: 'a',
            product_type: 'INSTANCE',
            product_reference: 'Standard_Compute_C1_v1',
            quantity: 180,
            amount: 0.3,
          },
        ],
      },
      lines,
      rows,
    )!;
    expect(view.mismatch).toBe(true);
    // A backend BigDecimal with 256 digits (monthly price not a multiple of 43,200) stays equal to the millionth.
    const odd = pricingRows(
      [{ product_type: 'INSTANCE', product_reference: 'x', amount: { amount: '36', currency: 'EUR' } }],
      [],
    );
    const oddView = estimationView(
      {
        amount: '0.0500000000000000000000000000001',
        requests: [{ name: 'o', product_reference: 'x', amount: '0.0500000000000000000000000000001' }],
      },
      [line('x', 1, 60, 'o')],
      odd,
    )!;
    expect(oddView.mismatch).toBe(false);
  });

  it('the price list: INSTANCE prices joined to the catalog, sorted by family then vCPU; an off-catalog type keeps its price', () => {
    const rows = pricingRows(
      [
        ...PRICES,
        {
          product_type: 'INSTANCE',
          product_reference: 'Standard_Unknown_X1',
          amount: { amount: '43.2', currency: 'EUR' },
        },
        { product_type: 'EGRESS', product_reference: 'egress', amount: { amount: '0.05', currency: 'EUR' } },
        { product_type: 'INSTANCE', product_reference: 'no-amount' },
      ],
      GRAAL_INSTANCE_TYPES,
    );
    expect(rows).toHaveLength(21);
    expect(rows[0]!.reference).toBe('Standard_Development_D0_v1');
    expect(rows.at(-1)!.reference).toBe('Standard_Unknown_X1');
    expect(rows.at(-1)!.unsized).toBe(true);
    expect(sameRatio(rows.at(-1)!.perMinute, dec('0.001'))).toBe(true);
    const gpu = rows.find((row) => row.reference === 'Standard_GPU_N2_v1')!;
    expect(gpu.gpus).toBe(2);
    expect(gpu.cpus).toBe(8);
    expect(
      otherPrices([{ product_type: 'egress', product_reference: 'egress', amount: { amount: 0.05 } }]),
    ).toEqual([{ type: 'EGRESS', reference: 'egress', amount: dec('0.05'), currency: 'EUR' }]);
  });

  it('display: 4 decimals for a per-minute price, memory in readable units', () => {
    expect(formatAmount(dec('0.0016'), 'EUR', 'fr-FR', 4)).toBe('0,0016 €');
    expect(formatAmount(dec('21.0282'), 'EUR', 'en', 2, 2)).toBe('€21.03');
    expect(toNumber(perMinute(dec('36')), 4)).toBe(0.0008);
    // Intl non-breaking spaces reduced to a plain space; the server's REAL form is in bytes (`DataSize#toString`).
    const plain = (value: string | null) => value?.replace(/\s/gu, ' ');
    expect(plain(formatMemory('512MB', 'fr'))).toBe('512 Mo');
    expect(plain(formatMemory('536870912B', 'fr'))).toBe('512 Mo');
    expect(plain(formatMemory('16GB', 'en'))).toBe('16 GB');
    expect(plain(formatMemory('8Gi', 'fr'))).toBe('8 Go');
    expect(formatMemory('beaucoup', 'fr')).toBe('beaucoup');
    expect(formatMemory(null, 'fr')).toBeNull();
  });
});
