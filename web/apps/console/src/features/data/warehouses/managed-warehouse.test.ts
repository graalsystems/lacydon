// SPDX-License-Identifier: Apache-2.0
import { ApiError } from '@graal/api';
import type { TFunction } from 'i18next';
import { describe, expect, it } from 'vitest';
import type { ContractInfrastructureFull } from '@/features/admin/infrastructures/infrastructure-api';
import {
  canStart,
  canStop,
  connectionAddress,
  isDedicatedSqlEngine,
  isDedicatedTrino,
  isManagedDatabase,
  managedCatalog,
  managedRefusal,
  managedServerErrors,
  statusPollInterval,
} from './managed-warehouse';
import { toWarehousePayload, warehouseDefaults, warehouseFields, warehouseSchema } from './warehouse-forms';

const t = ((key: string, options?: Record<string, unknown>) =>
  options ? `${key} ${JSON.stringify(options)}` : key) as unknown as TFunction;

const k8s = (namespace?: string) => ({
  type: 'kubernetes',
  mode: 'kubeconfig',
  ...(namespace ? { namespace } : {}),
});
const INFRASTRUCTURES: ContractInfrastructureFull[] = [
  { id: 'inf_global', name: 'graal-run', type: 'kubernetes', trusted: true, target: k8s() },
  {
    id: 'inf_private',
    name: 'warehouses',
    type: 'private',
    trusted: true,
    target: k8s('graal-warehouses'),
    allowed_instance_types: ['S_D2'],
  },
  { id: 'inf_client', name: 'client', type: 'private', trusted: false, target: k8s('data') },
  { id: 'inf_no_ns', name: 'no-ns', type: 'private', trusted: true, target: k8s() },
  { id: 'inf_vm', name: 'vm', type: 'private', trusted: true, target: { type: 'baremetal' } },
  { id: 'inf_all', name: 'tout', type: 'private', trusted: true, target: k8s('ns-all') },
];
const TYPES = [
  { id: 'S_D2', cpus: 2, memory: '4Gi' },
  { id: 'S_D4', cpus: 4, memory: '8Gi' },
];
const catalog = managedCatalog(INFRASTRUCTURES, TYPES);

describe('infrastructures of a managed database (ADR 0100)', () => {
  // The public view of the API: no `target` (the platform administrator alone receives it).
  it('says a shared infrastructure is shared, and leaves a target it is not shown to the server', () => {
    const hidden = managedCatalog(
      [
        { id: 'inf_shared', name: 'demo', type: 'shared', trusted: true },
        { id: 'inf_own', name: 'own', type: 'private', trusted: true },
      ],
      TYPES,
    );
    expect(hidden.refused).toEqual([{ id: 'inf_shared', name: 'demo', reason: 'shared' }]);
    expect(hidden.selectable.map((item) => item.id)).toEqual(['inf_own']);
  });

  it('only trusted, private Kubernetes infrastructures with their own namespace are offered', () => {
    expect(catalog.selectable.map((item) => item.id)).toEqual(['inf_private', 'inf_all']);
    expect(catalog.refused).toEqual([
      { id: 'inf_global', name: 'graal-run', reason: 'shared' },
      { id: 'inf_client', name: 'client', reason: 'untrusted' },
      { id: 'inf_no_ns', name: 'no-ns', reason: 'noNamespace' },
      { id: 'inf_vm', name: 'vm', reason: 'notKubernetes' },
    ]);
  });

  it('instance types are those allowed by the infrastructure, failing that the whole catalog', () => {
    // Label of the shared formatter (`Intl`: non-breaking spaces, reduced to a plain space to compare).
    expect(
      catalog.selectable[0]?.instanceTypes.map((option) => ({
        ...option,
        label: option.label.replace(/\s/gu, ' '),
      })),
    ).toEqual([{ value: 'S_D2', label: 'S_D2 — 2 vCPU · 4 GB' }]);
    expect(catalog.selectable[1]?.instanceTypes.map((option) => option.value)).toEqual(['S_D2', 'S_D4']);
  });

  it('one reason per refusal, sharing before trust', () => {
    expect(managedRefusal({ type: 'kubernetes', trusted: false, target: k8s('x') })).toBe('shared');
    expect(managedRefusal({ type: 'private', trusted: false, target: k8s('x') })).toBe('untrusted');
    expect(managedRefusal({ type: 'private', trusted: true, target: k8s('x') })).toBeUndefined();
  });
});

describe('form of a managed database', () => {
  const schema = warehouseSchema(t, catalog);
  const managed = {
    ...warehouseDefaults(catalog),
    name: 'analytics',
    engine: 'postgresql',
    hosting: 'managed',
    infrastructure: 'inf_private',
    database: 'analytics',
  };

  it('defaults: 10Gi volume, csi-rbd-sc class, first allowed type of each infrastructure', () => {
    expect(warehouseDefaults(catalog)).toMatchObject({
      hosting: 'external',
      storageSize: '10Gi',
      storageClass: 'csi-rbd-sc',
      instanceType_0: 'S_D2',
      instanceType_1: 'S_D2',
      infrastructure: '',
    });
  });

  it('a managed body: infrastructure, instance type of that infrastructure, volume, database', () => {
    expect(schema.safeParse(managed).success).toBe(true);
    expect(toWarehousePayload(managed, catalog)).toEqual({
      name: 'analytics',
      type: 'managed',
      infrastructure_id: 'inf_private',
      options: {
        type: 'postgresql',
        database: 'analytics',
        instance_type: 'S_D2',
        storage_size: '10Gi',
        storage_class: 'csi-rbd-sc',
      },
    });
    const second = { ...managed, infrastructure: 'inf_all', instanceType_1: 'S_D4', storageSize: '' };
    expect(toWarehousePayload(second, catalog)).toMatchObject({
      infrastructure_id: 'inf_all',
      options: { instance_type: 'S_D4', storage_size: '10Gi' },
    });
  });

  it('no host, account or password: the server sets them', () => {
    const visible = warehouseFields(t, catalog)
      .filter((field) => !field.visibleWhen || field.visibleWhen(managed))
      .map((field) => field.name);
    expect(visible).toEqual(
      expect.arrayContaining(['infrastructure', 'instanceType_0', 'storageSize', 'storageClass', 'database']),
    );
    expect(visible).not.toEqual(expect.arrayContaining(['host']));
    expect(visible).not.toContain('username');
    expect(visible).not.toContain('password');
    expect(visible).not.toContain('instanceType_1');
  });

  it('refusal before the round trip: infrastructure, class, size, database name', () => {
    const result = schema.safeParse({
      ...managed,
      infrastructure: 'inf_client',
      storageClass: '',
      storageSize: '10 Go',
      database: 'ma-base',
    });
    const paths = result.success ? [] : result.error.issues.map((issue) => issue.path.join('.'));
    expect(paths).toEqual(['infrastructure', 'storageSize', 'storageClass', 'database']);
    expect(schema.safeParse({ ...managed, instanceType_0: 'S_D4' }).success).toBe(false);
  });

  it('the list of discarded infrastructures is told in the field help', () => {
    const field = warehouseFields(t, catalog).find((item) => item.name === 'infrastructure');
    expect(field?.description).toContain('managedWarehouse.refusals.untrusted');
    expect(field?.options?.map((option) => option.value)).toEqual(['inf_private', 'inf_all']);
  });

  it('ADR 0104: a Trino is dedicated — infrastructure and instance type required, no volume or database', () => {
    const trino = { ...warehouseDefaults(catalog), name: 'conso-sql', engine: 'trino' };
    const missing = schema.safeParse(trino);
    const paths = missing.success ? [] : missing.error.issues.map((issue) => issue.path.join('.'));
    expect(paths).toEqual(['infrastructure']);
    const chosen = { ...trino, infrastructure: 'inf_all', instanceType_1: 'S_D4' };
    expect(schema.safeParse(chosen).success).toBe(true);
    expect(toWarehousePayload(chosen, catalog)).toEqual({
      name: 'conso-sql',
      type: 'managed',
      infrastructure_id: 'inf_all',
      options: { type: 'trino', instance_type: 'S_D4' },
    });
    const visible = warehouseFields(t, catalog)
      .filter((field) => !field.visibleWhen || field.visibleWhen(chosen))
      .map((field) => field.name);
    expect(visible).toEqual(expect.arrayContaining(['infrastructure', 'instanceType_1']));
    for (const name of ['hosting', 'storageSize', 'storageClass', 'database', 'host', 'username', 'password'])
      expect(visible).not.toContain(name);
    // An instance type outside those of the infrastructure: rejected before the round trip.
    expect(schema.safeParse({ ...chosen, instanceType_1: 'unknown' }).success).toBe(false);
  });

  it('MySQL / MariaDB / PostgreSQL only: Trino and Oracle have no hosting choice', () => {
    const hosting = warehouseFields(t, catalog).find((field) => field.name === 'hosting');
    expect(hosting?.visibleWhen?.({ engine: 'mariadb' })).toBe(true);
    expect(hosting?.visibleWhen?.({ engine: 'oracle' })).toBe(false);
    expect(hosting?.visibleWhen?.({ engine: 'trino' })).toBe(false);
  });
});

describe('detail of a managed database', () => {
  const warehouse = {
    id: 'dwh_1',
    type: 'managed',
    status: 'running',
    options: { type: 'mysql', host: 'dw-1.ns.svc', port: 3306 },
  };
  it('recognized, host:port address set by the server', () => {
    expect(isManagedDatabase(warehouse)).toBe(true);
    expect(isManagedDatabase({ type: 'managed', options: { type: 'trino' } })).toBe(false);
    expect(isManagedDatabase({ type: 'external', options: { type: 'mysql' } })).toBe(false);
    expect(connectionAddress(warehouse)).toBe('dw-1.ns.svc:3306');
  });
  it('start when it is stopped, stop when it is running', () => {
    expect(canStart('stopped')).toBe(true);
    expect(canStart('running')).toBe(false);
    expect(canStart('starting')).toBe(false);
    expect(canStop('stopped')).toBe(false);
    expect(canStop('failed')).toBe(true);
  });
});

describe('server refusals, by their code', () => {
  const error = (status: number, code: string, reason: string) =>
    new ApiError(status, { code, message: 'Bad request', reason });

  it('INFRASTRUCTURE_WORKLOAD_UNSUPPORTED: on the infrastructure field, with the server reason', () => {
    const mapped = managedServerErrors(
      t,
      error(400, 'INFRASTRUCTURE_WORKLOAD_UNSUPPORTED', 'namespace graal-run is the run namespace'),
      'instanceType_0',
    );
    expect(mapped.fields).toEqual({ infrastructure: 'managedWarehouse.errors.workloadUnsupportedField' });
    expect(mapped.message).toContain('namespace graal-run is the run namespace');
  });

  it('MISSING_PARAMETER: the named parameter designates its field', () => {
    expect(
      managedServerErrors(t, error(400, 'MISSING_PARAMETER', 'Parameter storage_class is mandatory'), 'x')
        .fields,
    ).toEqual({ storageClass: 'managedWarehouse.errors.missingField' });
    expect(
      managedServerErrors(
        t,
        error(400, 'MISSING_PARAMETER', 'Parameter instance_type is mandatory'),
        'instanceType_1',
      ).fields,
    ).toEqual({ instanceType_1: 'managedWarehouse.errors.missingField' });
  });

  it('an unknown code (501 included) lets the pattern speak', () => {
    expect(managedServerErrors(t, error(501, 'feature_disabled', 'x'), 'x')).toEqual({});
  });
});

describe('dedicated SQL engine (mirror of `DataWarehouseEngines.isDedicatedSqlEngine`)', () => {
  const engine = (type: string) => ({
    type: 'managed',
    infrastructure_id: 'inf_private',
    options: { type, host: 'dw-abc.graal-warehouses.svc' },
  });

  it('a Trino or a Starburst that graal deploys on an infrastructure', () => {
    expect(isDedicatedSqlEngine(engine('trino'))).toBe(true);
    expect(isDedicatedSqlEngine(engine('starburst'))).toBe(true);
    expect(isDedicatedTrino(engine('trino'))).toBe(true);
    expect(isDedicatedTrino(engine('starburst'))).toBe(false);
  });

  it('not without the server host, the infrastructure, the managed type or an SQL engine', () => {
    const trino = engine('trino');
    for (const warehouse of [
      undefined,
      { ...trino, options: { type: 'trino' } },
      { ...trino, options: { type: 'trino', host: ' ' } },
      { ...trino, infrastructure_id: '' },
      { ...trino, infrastructure_id: undefined },
      { ...trino, type: 'external' },
      engine('postgresql'),
    ]) {
      expect(isDedicatedSqlEngine(warehouse), JSON.stringify(warehouse)).toBe(false);
      expect(isDedicatedTrino(warehouse)).toBe(false);
    }
  });
});

describe('reading the state again', () => {
  const engine = (status: string) => ({
    type: 'managed',
    status,
    infrastructure_id: 'inf_private',
    options: { type: 'trino', host: 'dw-abc.graal-warehouses.svc' },
  });
  const database = { type: 'managed', status: 'starting', options: { type: 'mysql' } };

  it('while a deployed warehouse is starting, then no more', () => {
    expect(statusPollInterval(engine('starting'), 0, 1_000)).toBe(3_000);
    expect(statusPollInterval(database, 0, 1_000)).toBe(3_000);
    for (const status of ['running', 'stopped', 'failed', 'unknown'])
      expect(statusPollInterval(engine(status), 0, 1_000), status).toBe(false);
    expect(statusPollInterval({ type: 'external', status: 'starting' }, 0, 1_000)).toBe(false);
  });

  it('for a while after a restart, even if the old pod still answers "running"', () => {
    expect(statusPollInterval(engine('running'), 5_000, 1_000)).toBe(3_000);
    expect(statusPollInterval(engine('running'), 5_000, 5_000)).toBe(false);
  });
});
