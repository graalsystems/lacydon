// SPDX-License-Identifier: Apache-2.0
import type { TFunction } from 'i18next';
import { z } from 'zod';
import type { FieldSpec, FormValues } from '@/components/patterns';
import type { ContractInstanceTypeFull } from '@/features/admin/infrastructures/infrastructure-api';
import {
  DEFAULT_STORAGE_CLASS,
  DEFAULT_STORAGE_SIZE,
  instanceTypeField,
  STORAGE_CLASS,
  STORAGE_SIZE,
  type ManagedCatalog,
} from '@/features/data/warehouses/managed-warehouse';
import {
  DATASTORE_ENGINES,
  isDataStoreEngine,
  type ContractDataStore,
  type ContractDataStoreEngine,
  type DataStoreEngineId,
  type DataStoreInput,
  type Neo4jEdition,
} from './datastore-api';
import {
  ecphoriaDefaults,
  ecphoriaIndexFields,
  ecphoriaAccessFields,
  ecphoriaIssues,
  toEcphoriaOptions,
} from './ecphoria-options';
import {
  allowedCopies,
  allowedReplicas,
  isSelectable,
  replicationBounds,
  replicationIssues,
  type ReplicationBounds,
} from './datastore-model';

/**
 * Forms of managed stores (ADR 0120): four-step creation wizard (engine, placement,
 * replication and cost, summary) and scaling of an existing store. Pure logic, tested by
 * `datastore-forms.test.ts`. The form values are flat (`replicas`, `copies`, `edition`…);
 * `toDataStorePayload` rebuilds the contract shape.
 *
 * Placement: exactly that of managed warehouses (ADR 0100 §1, `RelayedWorkloads.managedRefusal`) — a
 * reliable Kubernetes infrastructure, private to the tenant, with its own namespace (`managedCatalog`), an
 * instance type PER infrastructure (`instanceType_<i>`), `10Gi` volume, mandatory Ceph class.
 */

export type CreateCatalogs = {
  engines: ContractDataStoreEngine[];
  managed: ManagedCatalog;
  projects: { value: string; label: string }[];
  instanceTypes: ContractInstanceTypeFull[];
};

export const engineOf = (catalogs: CreateCatalogs, engine: unknown): ContractDataStoreEngine | undefined =>
  catalogs.engines.find((item) => item.engine === engine);

const text = (value: unknown) => (typeof value === 'string' ? value.trim() : '');
const integer = (value: unknown) => (typeof value === 'string' ? Number(value) : Number(value ?? NaN));

export const editionValue = (values: FormValues): Neo4jEdition | undefined =>
  values['engine'] === 'neo4j'
    ? values['edition'] === 'enterprise'
      ? 'enterprise'
      : 'community'
    : undefined;

/** The replication bounds for the engine and edition chosen in the form. */
export const boundsFor = (catalogs: CreateCatalogs, values: FormValues): ReplicationBounds =>
  replicationBounds(engineOf(catalogs, values['engine']), editionValue(values));

/** The first selectable engine, or none (the "Engine" step says so). */
export function firstSelectable(engines: ContractDataStoreEngine[]): DataStoreEngineId | '' {
  for (const engine of DATASTORE_ENGINES) {
    if (isSelectable(engines.find((item) => item.engine === engine))) return engine;
  }
  return '';
}

/** Index, in the catalog, of the chosen infrastructure (its "instance type" field). */
export const chosenIndex = (catalog: ManagedCatalog, values: FormValues) =>
  Math.max(
    catalog.selectable.findIndex((infrastructure) => infrastructure.id === values['infrastructure']),
    0,
  );

export const instanceTypeOf = (catalog: ManagedCatalog, values: FormValues): string =>
  text(values[instanceTypeField(chosenIndex(catalog, values))]);

export function datastoreDefaults(catalogs: CreateCatalogs, projectId?: string): FormValues {
  const engine = firstSelectable(catalogs.engines);
  const bounds = replicationBounds(engineOf(catalogs, engine), engine === 'neo4j' ? 'community' : undefined);
  return {
    engine,
    edition: 'community',
    name: '',
    description: '',
    project: projectId ?? catalogs.projects[0]?.value ?? '',
    infrastructure:
      catalogs.managed.selectable.length === 1 ? (catalogs.managed.selectable[0]?.id ?? '') : '',
    storageSize: DEFAULT_STORAGE_SIZE,
    storageClass: DEFAULT_STORAGE_CLASS,
    replicas: String(bounds.preferred),
    copies: '1',
    ...ecphoriaDefaults(),
    ...Object.fromEntries(
      catalogs.managed.selectable.map((infrastructure, index) => [
        instanceTypeField(index),
        infrastructure.instanceTypes[0]?.value ?? '',
      ]),
    ),
  };
}

/** Choosing an engine (or an edition) resets replication to ITS default: the bounds have changed. */
export function resetReplication(
  catalogs: CreateCatalogs,
  values: FormValues,
): { replicas: string; copies: string } {
  return { replicas: String(boundsFor(catalogs, values).preferred), copies: '1' };
}

// ── Step 1: engine ────────────────────────────────────────────────────────────

export function engineSchema(t: TFunction, catalogs: CreateCatalogs) {
  return z.custom<FormValues>().superRefine((values, context) => {
    const engine = engineOf(catalogs, values['engine']);
    if (!isDataStoreEngine(values['engine']) || !isSelectable(engine)) {
      context.addIssue({ code: 'custom', path: ['engine'], message: t('datastores.form.errors.engine') });
      return;
    }
    const edition = editionValue(values);
    if (edition && !replicationBounds(engine).editions.includes(edition))
      context.addIssue({ code: 'custom', path: ['edition'], message: t('datastores.form.errors.edition') });
  });
}

/** The Neo4j edition: those the tenant's policy allows (Enterprise: attested license). */
export function editionFields(t: TFunction, engine: ContractDataStoreEngine | undefined): FieldSpec[] {
  const editions = replicationBounds(engine).editions;
  return [
    {
      name: 'edition',
      kind: 'select',
      label: t('datastores.form.fields.edition'),
      description: t('datastores.form.fields.editionHelp'),
      required: true,
      options: editions.map((edition) => ({ value: edition, label: t(`datastores.editions.${edition}`) })),
      visibleWhen: (values) => values['engine'] === 'neo4j',
    },
  ];
}

// ── "Ecphoria options" step ───────────────────────────────────────────────────

/** The step's fields: the index, then access (keys by fingerprint, external clients). */
export const ecphoriaStepFields = (t: TFunction): FieldSpec[] => [
  ...ecphoriaIndexFields(t),
  ...ecphoriaAccessFields(t),
];

/** Only Ecphoria has options to set; for the other engines the step passes. */
export function optionsSchema(t: TFunction) {
  return z.custom<FormValues>().superRefine((values, context) => {
    if (values['engine'] !== 'ecphoria') return;
    for (const issue of ecphoriaIssues(t, values))
      context.addIssue({ code: 'custom', path: [issue.path], message: issue.message });
  });
}

// ── Step 2: placement ─────────────────────────────────────────────────────────

/** The discarded infrastructures and their reason, in the field help (a select option cannot be greyed out). */
function infrastructureHelp(t: TFunction, catalog: ManagedCatalog): string {
  const help = t('datastores.form.fields.infrastructureHelp');
  const lead = catalog.selectable.length === 0 ? `${t('datastores.form.noInfrastructure')} ` : '';
  if (catalog.refused.length === 0) return `${lead}${help}`;
  const refused = catalog.refused
    .map((item) =>
      t('managedWarehouse.refusedItem', {
        name: item.name,
        reason: t(`managedWarehouse.refusals.${item.reason}`),
      }),
    )
    .join(', ');
  return `${lead}${help} ${t('managedWarehouse.refused', { list: refused })}`;
}

export function placementFields(t: TFunction, catalogs: CreateCatalogs): FieldSpec[] {
  const catalog = catalogs.managed;
  return [
    {
      name: 'name',
      kind: 'text',
      label: t('datastores.form.fields.name'),
      required: true,
      placeholder: 'embeddings-docs',
    },
    {
      name: 'project',
      kind: 'select',
      label: t('datastores.form.fields.project'),
      description: t('datastores.form.fields.projectHelp'),
      required: true,
      options: catalogs.projects,
    },
    {
      name: 'description',
      kind: 'textarea',
      label: t('datastores.form.fields.description'),
      rows: 2,
      wide: true,
    },
    {
      name: 'infrastructure',
      kind: 'select',
      label: t('datastores.form.fields.infrastructure'),
      description: infrastructureHelp(t, catalog),
      required: true,
      wide: true,
      options: catalog.selectable.map((infrastructure) => ({
        value: infrastructure.id,
        label: infrastructure.namespace
          ? t('managedWarehouse.infrastructureOption', {
              name: infrastructure.name,
              namespace: infrastructure.namespace,
            })
          : infrastructure.name,
      })),
    },
    ...catalog.selectable.map((infrastructure, index): FieldSpec => ({
      name: instanceTypeField(index),
      kind: 'select',
      label: t('datastores.form.fields.instanceType'),
      description: t('datastores.form.fields.instanceTypeHelp', { name: infrastructure.name }),
      required: true,
      wide: true,
      options: infrastructure.instanceTypes,
      visibleWhen: (values) =>
        values['infrastructure'] === infrastructure.id || (index === 0 && !values['infrastructure']),
    })),
    {
      name: 'storageSize',
      kind: 'text',
      label: t('datastores.form.fields.storageSize'),
      description: t('datastores.form.fields.storageSizeHelp'),
      placeholder: DEFAULT_STORAGE_SIZE,
    },
    {
      name: 'storageClass',
      kind: 'text',
      label: t('datastores.form.fields.storageClass'),
      description: t('datastores.form.fields.storageClassHelp'),
      required: true,
      placeholder: DEFAULT_STORAGE_CLASS,
    },
  ];
}

export function placementSchema(t: TFunction, catalogs: CreateCatalogs) {
  const catalog = catalogs.managed;
  return z.custom<FormValues>().superRefine((values, context) => {
    const name = text(values['name']);
    if (name === '') context.addIssue({ code: 'custom', path: ['name'], message: 'required' });
    else if (name.length > 255) context.addIssue({ code: 'custom', path: ['name'], message: 'tooLong' });
    if (text(values['project']) === '')
      context.addIssue({ code: 'custom', path: ['project'], message: 'required' });
    const index = catalog.selectable.findIndex((item) => item.id === values['infrastructure']);
    if (index < 0) {
      context.addIssue({ code: 'custom', path: ['infrastructure'], message: 'required' });
    } else {
      const field = instanceTypeField(index);
      const allowed = catalog.selectable[index]?.instanceTypes.map((option) => option.value) ?? [];
      if (!allowed.includes(text(values[field])))
        context.addIssue({ code: 'custom', path: [field], message: 'required' });
    }
    const size = text(values['storageSize']);
    if (size !== '' && !STORAGE_SIZE.test(size))
      context.addIssue({
        code: 'custom',
        path: ['storageSize'],
        message: t('managedWarehouse.errors.storageSize'),
      });
    const storageClass = text(values['storageClass']);
    if (storageClass === '')
      context.addIssue({ code: 'custom', path: ['storageClass'], message: 'required' });
    else if (!STORAGE_CLASS.test(storageClass))
      context.addIssue({
        code: 'custom',
        path: ['storageClass'],
        message: t('managedWarehouse.errors.storageClass'),
      });
  });
}

// ── Step 3: replication ───────────────────────────────────────────────────────

/** Replicas and copies, bounded by the effective policy: only the allowed values are offered. */
export function replicationFields(t: TFunction, bounds: ReplicationBounds, replicas: number): FieldSpec[] {
  const replicaOptions = allowedReplicas(bounds).map((value) => ({
    value: String(value),
    label: t('datastores.form.replicaOption', { count: value }),
  }));
  const copyOptions = allowedCopies(bounds, Number.isFinite(replicas) ? replicas : bounds.min).map(
    (value) => ({
      value: String(value),
      label: t('datastores.form.copyOption', { count: value }),
    }),
  );
  return [
    {
      name: 'replicas',
      kind: 'select',
      label: t('datastores.form.fields.replicas'),
      description: t('datastores.form.fields.replicasHelp', {
        min: bounds.min,
        max: bounds.max,
        forbidden: bounds.forbidden.join(', ') || '—',
      }),
      required: true,
      options: replicaOptions,
    },
    {
      name: 'copies',
      kind: 'select',
      label: t('datastores.form.fields.copies'),
      description: bounds.copies
        ? t('datastores.form.fields.copiesHelp', { max: bounds.maxCopies })
        : t('datastores.form.fields.copiesNone'),
      required: true,
      options: copyOptions,
    },
  ];
}

/** Translated message of a replication refusal (same rules as the server). */
export function replicationMessages(
  t: TFunction,
  bounds: ReplicationBounds,
  replicas: number,
  copies: number,
) {
  return replicationIssues(bounds, replicas, copies).map((issue) => ({
    field: issue.field,
    message: t(`datastores.form.errors.${issue.key}`, {
      value: issue.value,
      min: bounds.min,
      max: issue.field === 'replicas' ? bounds.max : bounds.maxCopies,
      replicas,
    }),
  }));
}

export function replicationSchema(t: TFunction, catalogs: CreateCatalogs) {
  return z.custom<FormValues>().superRefine((values, context) => {
    const bounds = boundsFor(catalogs, values);
    for (const { field, message } of replicationMessages(
      t,
      bounds,
      integer(values['replicas']),
      integer(values['copies']),
    ))
      context.addIssue({ code: 'custom', path: [field], message });
  });
}

// ── Charge utile ──────────────────────────────────────────────────────────────

export function toDataStorePayload(values: FormValues, catalogs: CreateCatalogs): DataStoreInput {
  const engine = values['engine'] as DataStoreEngineId;
  const edition = editionValue(values);
  const description = text(values['description']);
  const storageSize = text(values['storageSize']);
  return {
    name: text(values['name']),
    ...(description ? { description } : {}),
    project_id: text(values['project']),
    infrastructure_id: text(values['infrastructure']),
    engine,
    instance_type: instanceTypeOf(catalogs.managed, values),
    storage_size: storageSize || DEFAULT_STORAGE_SIZE,
    storage_class: text(values['storageClass']),
    replication: { replicas: integer(values['replicas']), copies: integer(values['copies']) },
    options: engine === 'ecphoria' ? toEcphoriaOptions(values) : edition ? { engine, edition } : { engine },
  };
}

// ── Scaling an existing store ─────────────────────────────────────────────────

/** Values of the scaling form: the CURRENT replicas and copies. */
export const scaleValues = (store: ContractDataStore): FormValues => ({
  replicas: String(store.replication?.replicas ?? 1),
  copies: String(store.replication?.copies ?? 1),
});

/**
 * The contract shape of a scaling: `toJsonPatch(store, payload)` only emits what changes
 * (`/replication/replicas`, `/replication/copies`). The rest of the store is copied as is.
 */
export const toScalePayload = (store: ContractDataStore, values: FormValues): ContractDataStore => ({
  ...store,
  replication: {
    ...store.replication,
    replicas: integer(values['replicas']),
    copies: integer(values['copies']),
  },
});

export function scaleSchema(t: TFunction, bounds: ReplicationBounds) {
  return z.custom<FormValues>().superRefine((values, context) => {
    for (const { field, message } of replicationMessages(
      t,
      bounds,
      integer(values['replicas']),
      integer(values['copies']),
    ))
      context.addIssue({ code: 'custom', path: [field], message });
  });
}
