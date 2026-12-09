// SPDX-License-Identifier: Apache-2.0
import { ApiError } from '@graal/api';
import type { TFunction } from 'i18next';
import { describe, expect, it } from 'vitest';
import type { ContractInfrastructureFull } from '@/features/admin/infrastructures/infrastructure-api';
import {
  canStart,
  canStop,
  connectionAddress,
  isManagedDatabase,
  managedCatalog,
  managedRefusal,
  managedServerErrors,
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
    id: 'inf_prive',
    name: 'entrepots',
    type: 'private',
    trusted: true,
    target: k8s('graal-entrepots'),
    allowed_instance_types: ['S_D2'],
  },
  { id: 'inf_client', name: 'client', type: 'private', trusted: false, target: k8s('donnees') },
  { id: 'inf_sans_ns', name: 'sans-ns', type: 'private', trusted: true, target: k8s() },
  { id: 'inf_vm', name: 'vm', type: 'private', trusted: true, target: { type: 'baremetal' } },
  { id: 'inf_tout', name: 'tout', type: 'private', trusted: true, target: k8s('ns-tout') },
];
const TYPES = [
  { id: 'S_D2', cpus: 2, memory: '4Gi' },
  { id: 'S_D4', cpus: 4, memory: '8Gi' },
];
const catalog = managedCatalog(INFRASTRUCTURES, TYPES);

describe('infrastructures d’une base gérée (ADR 0100)', () => {
  it('seules les infrastructures Kubernetes fiables, privées, à namespace propre sont proposées', () => {
    expect(catalog.selectable.map((item) => item.id)).toEqual(['inf_prive', 'inf_tout']);
    expect(catalog.refused).toEqual([
      { id: 'inf_global', name: 'graal-run', reason: 'shared' },
      { id: 'inf_client', name: 'client', reason: 'untrusted' },
      { id: 'inf_sans_ns', name: 'sans-ns', reason: 'noNamespace' },
      { id: 'inf_vm', name: 'vm', reason: 'notKubernetes' },
    ]);
  });

  it('les types d’instance sont ceux autorisés par l’infrastructure, à défaut tout le catalogue', () => {
    // Libellé du formateur partagé (`Intl` : espaces insécables, ramenés à l'espace pour comparer).
    expect(
      catalog.selectable[0]?.instanceTypes.map((option) => ({
        ...option,
        label: option.label.replace(/\s/gu, ' '),
      })),
    ).toEqual([{ value: 'S_D2', label: 'S_D2 — 2 vCPU · 4 Go' }]);
    expect(catalog.selectable[1]?.instanceTypes.map((option) => option.value)).toEqual(['S_D2', 'S_D4']);
  });

  it('une raison par refus, la fiabilité avant le partage', () => {
    expect(managedRefusal({ type: 'kubernetes', trusted: false, target: k8s('x') })).toBe('untrusted');
    expect(managedRefusal({ type: 'private', trusted: true, target: k8s('x') })).toBeUndefined();
  });
});

describe('formulaire d’une base gérée', () => {
  const schema = warehouseSchema(t, catalog);
  const managed = {
    ...warehouseDefaults(catalog),
    name: 'analytics',
    engine: 'postgresql',
    hosting: 'managed',
    infrastructure: 'inf_prive',
    database: 'analytics',
  };

  it('défauts : volume 10Gi, classe csi-rbd-sc, premier type autorisé de chaque infrastructure', () => {
    expect(warehouseDefaults(catalog)).toMatchObject({
      hosting: 'external',
      storageSize: '10Gi',
      storageClass: 'csi-rbd-sc',
      instanceType_0: 'S_D2',
      instanceType_1: 'S_D2',
      infrastructure: '',
    });
  });

  it('un corps managed : infrastructure, type d’instance de cette infrastructure, volume, base', () => {
    expect(schema.safeParse(managed).success).toBe(true);
    expect(toWarehousePayload(managed, catalog)).toEqual({
      name: 'analytics',
      type: 'managed',
      infrastructure_id: 'inf_prive',
      options: {
        type: 'postgresql',
        database: 'analytics',
        instance_type: 'S_D2',
        storage_size: '10Gi',
        storage_class: 'csi-rbd-sc',
      },
    });
    const second = { ...managed, infrastructure: 'inf_tout', instanceType_1: 'S_D4', storageSize: '' };
    expect(toWarehousePayload(second, catalog)).toMatchObject({
      infrastructure_id: 'inf_tout',
      options: { instance_type: 'S_D4', storage_size: '10Gi' },
    });
  });

  it('ni hôte, ni compte, ni mot de passe : le serveur les pose', () => {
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

  it('refus avant l’aller-retour : infrastructure, classe, taille, nom de base', () => {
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

  it('la liste des infrastructures écartées est dite dans l’aide du champ', () => {
    const field = warehouseFields(t, catalog).find((item) => item.name === 'infrastructure');
    expect(field?.description).toContain('managedWarehouse.refusals.untrusted');
    expect(field?.options?.map((option) => option.value)).toEqual(['inf_prive', 'inf_tout']);
  });

  it('ADR 0104 : un Trino est dédié — infrastructure et type d’instance exigés, ni volume ni base', () => {
    const trino = { ...warehouseDefaults(catalog), name: 'conso-sql', engine: 'trino' };
    const missing = schema.safeParse(trino);
    const paths = missing.success ? [] : missing.error.issues.map((issue) => issue.path.join('.'));
    expect(paths).toEqual(['infrastructure']);
    const chosen = { ...trino, infrastructure: 'inf_tout', instanceType_1: 'S_D4' };
    expect(schema.safeParse(chosen).success).toBe(true);
    expect(toWarehousePayload(chosen, catalog)).toEqual({
      name: 'conso-sql',
      type: 'managed',
      infrastructure_id: 'inf_tout',
      options: { type: 'trino', instance_type: 'S_D4' },
    });
    const visible = warehouseFields(t, catalog)
      .filter((field) => !field.visibleWhen || field.visibleWhen(chosen))
      .map((field) => field.name);
    expect(visible).toEqual(expect.arrayContaining(['infrastructure', 'instanceType_1']));
    for (const name of ['hosting', 'storageSize', 'storageClass', 'database', 'host', 'username', 'password'])
      expect(visible).not.toContain(name);
    // Un type d'instance hors de ceux de l'infrastructure : refusé avant l'aller-retour.
    expect(schema.safeParse({ ...chosen, instanceType_1: 'inconnu' }).success).toBe(false);
  });

  it('MySQL / MariaDB / PostgreSQL seulement : Trino et Oracle n’ont pas le choix d’hébergement', () => {
    const hosting = warehouseFields(t, catalog).find((field) => field.name === 'hosting');
    expect(hosting?.visibleWhen?.({ engine: 'mariadb' })).toBe(true);
    expect(hosting?.visibleWhen?.({ engine: 'oracle' })).toBe(false);
    expect(hosting?.visibleWhen?.({ engine: 'trino' })).toBe(false);
  });
});

describe('détail d’une base gérée', () => {
  const warehouse = {
    id: 'dwh_1',
    type: 'managed',
    status: 'running',
    options: { type: 'mysql', host: 'dw-1.ns.svc', port: 3306 },
  };
  it('reconnue, adresse host:port posée par le serveur', () => {
    expect(isManagedDatabase(warehouse)).toBe(true);
    expect(isManagedDatabase({ type: 'managed', options: { type: 'trino' } })).toBe(false);
    expect(isManagedDatabase({ type: 'external', options: { type: 'mysql' } })).toBe(false);
    expect(connectionAddress(warehouse)).toBe('dw-1.ns.svc:3306');
  });
  it('démarrer quand elle est arrêtée, arrêter quand elle tourne', () => {
    expect(canStart('stopped')).toBe(true);
    expect(canStart('running')).toBe(false);
    expect(canStart('starting')).toBe(false);
    expect(canStop('stopped')).toBe(false);
    expect(canStop('failed')).toBe(true);
  });
});

describe('refus du serveur, par leur code', () => {
  const error = (status: number, code: string, reason: string) =>
    new ApiError(status, { code, message: 'Bad request', reason });

  it('INFRASTRUCTURE_WORKLOAD_UNSUPPORTED : sur le champ infrastructure, avec la raison du serveur', () => {
    const mapped = managedServerErrors(
      t,
      error(400, 'INFRASTRUCTURE_WORKLOAD_UNSUPPORTED', 'namespace graal-run is the run namespace'),
      'instanceType_0',
    );
    expect(mapped.fields).toEqual({ infrastructure: 'managedWarehouse.errors.workloadUnsupportedField' });
    expect(mapped.message).toContain('namespace graal-run is the run namespace');
  });

  it('MISSING_PARAMETER : le paramètre nommé désigne son champ', () => {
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

  it('un code inconnu (501 compris) laisse le pattern parler', () => {
    expect(managedServerErrors(t, error(501, 'feature_disabled', 'x'), 'x')).toEqual({});
  });
});
