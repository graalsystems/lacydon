// SPDX-License-Identifier: Apache-2.0
import type { ContractTask } from '@/api/contract';
import type { EditorStep } from './workflow-graph';

/**
 * The `c360-refresh` workflow of production, for the tests (same shape as the mockup,
 * `mocks/db.ts`): eight extractions in parallel, each wired to its source and all writing into
 * `c360-base-dlt`, a condition, the transformation that reads `c360-base`, the policy check. Positions
 * saved as in production: one column, 120 px per row — tighter than the cards with chips.
 */
export const C360_EXTRACTS: [string, string][] = [
  ['boondmanager', 'cnx_boond'],
  ['pennylane', 'cnx_pennylane'],
  ['ga', 'cnx_ga'],
  ['entra', 'cnx_entra'],
  ['webflow', 'cnx_webflow'],
  ['linkedin', 'cnx_linkedin'],
  ['iris', 'cnx_iris'],
  ['contracts', 'cnx_boond'],
];

export const C360_TASKS: ContractTask[] = [
  ...C360_EXTRACTS.map(([name], index) => ({
    name: `extract-${name}`,
    type: 'job',
    ref: `job_${name}`,
    ...(name === 'boondmanager' || name === 'contracts' ? { lock: 'api-boond' } : {}),
    position: { x: 40, y: 40 + index * 120 },
  })),
  {
    name: 'critical-sources',
    type: 'condition',
    expression: 'true',
    depends: C360_EXTRACTS.map(([name]) => `extract-${name}`),
    position: { x: 340, y: 40 },
  },
  {
    name: 'transform',
    type: 'job',
    ref: 'job_transform',
    depends: ['critical-sources'],
    position: { x: 640, y: 40 },
  },
  { name: 'policies', type: 'job', ref: 'job_policies', depends: ['transform'], position: { x: 940, y: 40 } },
];

export const C360_STEPS: EditorStep[] = C360_TASKS.map((task, index) => ({ id: `step-${index + 1}`, task }));

export const C360_JOBS = [
  ...C360_EXTRACTS.map(([name, source]) => ({
    id: `job_${name}`,
    options: {
      type: 'dlt',
      connection_bindings: [
        { connection_id: source, role: 'source', prefix: name.toUpperCase() },
        { connection_id: 'cnx_base_dlt', role: 'destination', prefix: 'DESTINATION__POSTGRES' },
      ],
    },
  })),
  {
    id: 'job_transform',
    options: {
      type: 'dbt',
      connection_bindings: [{ connection_id: 'cnx_base', role: 'source', prefix: 'DBT' }],
    },
  },
  { id: 'job_policies', options: { type: 'docker' } },
];

export const C360_CONNECTIONS = [
  { id: 'cnx_boond', name: 'c360-ui-boondmanager-com', type: 'http' },
  { id: 'cnx_pennylane', name: 'c360-app-pennylane-com-france', type: 'http' },
  { id: 'cnx_ga', name: 'c360-analyticsdata-googleapis-com', type: 'http' },
  { id: 'cnx_entra', name: 'c360-login-microsoftonline-com', type: 'http' },
  { id: 'cnx_webflow', name: 'c360-api-webflow-com', type: 'http' },
  { id: 'cnx_linkedin', name: 'c360-api-linkedin-com', type: 'http' },
  { id: 'cnx_iris', name: 'c360-iris', type: 'postgresql' },
  { id: 'cnx_base_dlt', name: 'c360-base-dlt', type: 'postgresql' },
  { id: 'cnx_base', name: 'c360-base', type: 'postgresql' },
];
