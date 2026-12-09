// SPDX-License-Identifier: Apache-2.0
import { screen } from '@testing-library/react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { resetRuntimeEnv } from '@/lib/env';
import { renderWithProviders, stubFetch } from '@/test/render';
import { asQualityStatus } from './lineage-api';
import { datasetLabel, layoutLineage, parseNodeId } from './lineage-layout';
import { orderChecks, runDatasets, RunQualityTab } from './run-tabs-l07';

describe('lignage — mise en page du graphe', () => {
  it('jeux lus à gauche, job au milieu, jeu écrit à droite', () => {
    const placed = layoutLineage({
      nodes: [
        { id: 'dataset:s3://b|out', kind: 'dataset' },
        { id: 'dataset:s3://b|in1', kind: 'dataset' },
        { id: 'job:j', kind: 'job' },
        { id: 'dataset:s3://b|in2', kind: 'dataset' },
      ],
      edges: [
        { from: 'dataset:s3://b|in1', to: 'job:j' },
        { from: 'dataset:s3://b|in2', to: 'job:j' },
        { from: 'job:j', to: 'dataset:s3://b|out' },
      ],
    });
    const layer = Object.fromEntries(placed.map((item) => [item.node.id, item.layer]));
    expect(layer).toEqual({
      'dataset:s3://b|out': 2,
      'dataset:s3://b|in1': 0,
      'job:j': 1,
      'dataset:s3://b|in2': 0,
    });
    // Deux nœuds dans la même couche ne se superposent pas.
    const firstLayer = placed.filter((item) => item.layer === 0).map((item) => item.y);
    expect(new Set(firstLayer).size).toBe(2);
  });

  it('un cycle ne boucle pas', () => {
    const placed = layoutLineage({
      nodes: [{ id: 'job:a' }, { id: 'dataset:n|x' }],
      edges: [
        { from: 'job:a', to: 'dataset:n|x' },
        { from: 'dataset:n|x', to: 'job:a' },
      ],
    });
    expect(placed).toHaveLength(2);
  });

  it('identifiants de nœud du backend (`dataset:<namespace>|<name>`, `job:<id>`)', () => {
    expect(parseNodeId('dataset:s3://energie-demo|curated/conso')).toEqual({
      kind: 'dataset',
      namespace: 's3://energie-demo',
      name: 'curated/conso',
    });
    expect(parseNodeId('job:job_2e44')).toEqual({ kind: 'job', jobId: 'job_2e44' });
    expect(parseNodeId('autre')).toBeUndefined();
    expect(datasetLabel('dataset:s3://b|raw/eco2mix')).toBe('raw/eco2mix');
    expect(asQualityStatus('WARNING')).toBe('warning');
    expect(asQualityStatus('inconnu')).toBeUndefined();
  });
});

describe('run — qualité et lignage', () => {
  afterEach(() => {
    resetRuntimeEnv();
    vi.unstubAllGlobals();
  });

  it('les contrôles en échec en tête, puis par gravité', () => {
    const ordered = orderChecks([
      { check: 'a', status: 'passed', severity: 'error' },
      { check: 'b', status: 'failed', severity: 'warning' },
      { check: 'c', status: 'failed', severity: 'error' },
      { check: 'd', status: 'passed', severity: 'warning' },
    ]);
    expect(ordered.map((check) => check.check)).toEqual(['c', 'b', 'a', 'd']);
  });

  it('jeux lus et écrits de tous les événements, dédoublonnés', () => {
    const { inputs, outputs } = runDatasets([
      { inputs: [{ namespace: 'n', name: 'a' }], outputs: [] },
      {
        inputs: [{ namespace: 'n', name: 'a', facets: { schema: { fields: [{ name: 'x' }] } } }],
        outputs: [{ namespace: 'n', name: 'b' }],
      },
    ]);
    expect(inputs).toHaveLength(1);
    expect(inputs[0]?.facets?.schema?.fields).toHaveLength(1);
    expect(outputs.map((dataset) => dataset.name)).toEqual(['b']);
  });

  it('un run sans rapport (404 du backend) : « pas de rapport », pas une erreur', async () => {
    stubFetch([
      {
        match: /\/quality$/u,
        status: 404,
        body: { code: 'RUN_NOT_FOUND', message: 'Run run_x doesn’t exist' },
        contentType: 'application/vnd.graal.systems.v1.error+json',
      },
    ]);
    renderWithProviders(<RunQualityTab tenantId="energie-demo" jobId="job_x" runId="run_x" />);
    expect(await screen.findByTestId('resource-state-empty')).toBeTruthy();
    expect(screen.queryByTestId('resource-state-error')).toBeNull();
  });

  it('un rapport : statut, résumé, contrôle en échec en première ligne', async () => {
    stubFetch([
      {
        match: /\/quality$/u,
        body: {
          run_id: 'run_x',
          status: 'warning',
          report: {
            checks: [
              { task_id: 'q', check: 'not_null', column: 'id', severity: 'error', status: 'passed' },
              {
                task_id: 'q',
                check: 'between',
                column: 'tmoy',
                severity: 'warning',
                status: 'failed',
                observed: 3,
              },
            ],
          },
        },
        contentType: 'application/vnd.graal.systems.v1.quality+json',
      },
    ]);
    renderWithProviders(<RunQualityTab tenantId="energie-demo" jobId="job_x" runId="run_x" />);
    const summary = await screen.findByTestId('run-quality-summary');
    expect(summary.querySelector('[data-quality="warning"]')).toBeTruthy();
    const rows = screen.getByTestId('run-quality-checks').querySelectorAll('tbody tr');
    expect(rows[0]?.textContent).toContain('between');
  });
});
