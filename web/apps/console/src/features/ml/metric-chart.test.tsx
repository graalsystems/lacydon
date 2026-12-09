// SPDX-License-Identifier: Apache-2.0
import { fireEvent, screen } from '@testing-library/react';
import { describe, expect, it } from 'vitest';
import { renderWithProviders } from '@/test/render';
import { MetricChart, type ChartSeries } from './metric-chart';
import type { MetricPoint } from './metrics';

const points = (key: string, values: [number, number][]): MetricPoint[] =>
  values.map(([step, value]) => ({ key, step, value, at: undefined }));

const gbr: ChartSeries = {
  id: 'run_gbr',
  name: 'gradient-boosting',
  slot: 0,
  points: points('rmse', [
    [10, 500],
    [20, 420],
    [30, 358.2],
  ]),
};
const rf: ChartSeries = {
  id: 'run_rf',
  name: 'random-forest',
  slot: 2,
  points: points('rmse', [
    [10, 450],
    [20, 392],
  ]),
};

describe('graphique d’une métrique', () => {
  it('un seul run : pas de légende, la dernière valeur en titre', () => {
    renderWithProviders(<MetricChart metric="rmse" series={[gbr]} locale="en" />);
    expect(screen.queryByRole('list', { name: 'Legend' })).toBeNull();
    expect(screen.getByTestId('metric-chart').textContent).toContain('358.2');
  });

  it('plusieurs runs : une légende qui nomme chaque run (la couleur n’est jamais seule)', () => {
    renderWithProviders(<MetricChart metric="rmse" series={[gbr, rf]} locale="en" />);
    const legend = screen.getByRole('list', { name: 'Legend' });
    expect(legend.textContent).toContain('gradient-boosting');
    expect(legend.textContent).toContain('random-forest');
  });

  it('chaque courbe double sa teinte par un motif de trait propre à son emplacement (WCAG 1.4.1)', () => {
    const mid: ChartSeries = { ...rf, id: 'run_mid', name: 'ridge', slot: 1 };
    renderWithProviders(<MetricChart metric="rmse" series={[gbr, mid, rf]} locale="en" />);
    const dashes = screen.getAllByTestId('metric-chart-line').map((line) => line.getAttribute('data-dash'));
    expect(dashes).toEqual(['solid', '6 4', '0 4']);
    expect(new Set(dashes).size).toBe(3);
  });

  it('au clavier, le curseur parcourt les pas et donne la valeur de CHAQUE run', () => {
    renderWithProviders(<MetricChart metric="rmse" series={[gbr, rf]} locale="en" />);
    const cursor = screen.getByRole('slider');
    expect(cursor.getAttribute('aria-valuemin')).toBe('10');
    expect(cursor.getAttribute('aria-valuemax')).toBe('30');
    fireEvent.focus(cursor);
    expect(cursor.getAttribute('aria-valuetext')).toBe('step 30 ; gradient-boosting 358.2 ; random-forest —');
    fireEvent.keyDown(cursor, { key: 'ArrowLeft' });
    expect(cursor.getAttribute('aria-valuenow')).toBe('20');
    expect(cursor.getAttribute('aria-valuetext')).toBe('step 20 ; gradient-boosting 420 ; random-forest 392');
    expect(screen.getByTestId('metric-chart-tooltip').textContent).toContain('392');
    fireEvent.keyDown(cursor, { key: 'Home' });
    expect(cursor.getAttribute('aria-valuenow')).toBe('10');
    fireEvent.keyDown(cursor, { key: 'Escape' });
    expect(screen.queryByTestId('metric-chart-tooltip')).toBeNull();
  });

  it('un point par run (un modèle linéaire n’itère pas) : des barres, valeur au bout', () => {
    const one = (series: ChartSeries, value: number): ChartSeries => ({
      ...series,
      points: points('r2', [[0, value]]),
    });
    renderWithProviders(<MetricChart metric="r2" series={[one(gbr, 0.86), one(rf, 0.81)]} locale="en" />);
    const bars = screen.getByTestId('metric-chart-bars');
    expect(bars.querySelectorAll('path')).toHaveLength(2);
    expect(bars.textContent).toContain('0.86');
    expect(bars.textContent).toContain('0.81');
    expect(screen.queryByRole('slider')).toBeNull();
  });

  it('aucun point : un état, pas un graphique vide', () => {
    renderWithProviders(<MetricChart metric="mae" series={[{ ...gbr, points: [] }]} locale="en" />);
    expect(screen.getByTestId('metric-chart').textContent).toContain('No point logged.');
  });
});
