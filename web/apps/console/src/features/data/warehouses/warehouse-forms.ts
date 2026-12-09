// SPDX-License-Identifier: Apache-2.0
import type { TFunction } from 'i18next';
import { z } from 'zod';
import {
  labelsField,
  labelsPayload,
  labelsSchema,
  labelsValue,
  type FieldSpec,
  type FormValues,
} from '@/components/patterns';
import {
  EXTERNAL_ENGINES,
  SNOWFLAKE_AUTHENTICATIONS,
  type ContractDataWarehouse,
  type ExternalEngine,
  type WarehouseInput,
} from './warehouse-api';
import {
  DATABASE,
  DEFAULT_STORAGE_CLASS,
  DEFAULT_STORAGE_SIZE,
  EMPTY_MANAGED_CATALOG,
  instanceTypeField,
  isManagedEngine,
  STORAGE_CLASS,
  STORAGE_SIZE,
  type ManagedCatalog,
} from './managed-warehouse';
import { WAREHOUSE_ENGINES } from './warehouse-model';

/**
 * Formulaires d'un entrepôt SQL (porting README #74, legacy `data/datawarehouse/new`) : création et
 * définition. Purs, testés par `warehouse-forms.test.ts`.
 *
 * Le legacy proposait Starburst, Synapse, Snowflake… dans un même formulaire radio. Ici, ce que le
 * backend sert : Trino DÉDIÉ (ADR 0104 : plus de Trino de la plateforme, un Trino est instancié sur une
 * infrastructure du locataire — sans elle, 501 `datawarehouse.trino-platform`) et les bases externes, DB2 et
 * Snowflake compris depuis l'ADR 0094. Starburst est coupé (501 `datawarehouse.starburst`, dette 53).
 * Snowflake se décrit par son COMPTE (l'hôte en est déduit par le serveur, port 443, toujours chiffré et
 * vérifié : ni hôte, ni port, ni chiffrement à choisir) et s'authentifie par mot de passe ou par paire de
 * clés (la clé privée PEM part dans `password`, scellée par le serveur, jamais relue).
 *
 * **Géré par graal (ADR 0100, 2026-10-28)** : pour PostgreSQL, MySQL et MariaDB, l'hébergement
 * « Géré par graal » remplace la connexion (hôte, port, compte, mot de passe) par un déploiement : une
 * infrastructure fiable et privée au locataire (`managed-warehouse.ts`), un type d'instance de cette
 * infrastructure, la taille et la classe du volume (Ceph RBD, jamais un disque local du nœud), le nom
 * de la base. Hôte, port et comptes sont posés par le serveur.
 */
/** Créer un entrepôt : `/datawarehouse/create` sur le LOCATAIRE (`CommonActions.DATAWAREHOUSE_CREATE`). */
export const warehouseCreateGuard = (tenantId: string) => ({
  permission: '/datawarehouse/create',
  resource: { type: 'tenant', id: tenantId },
});

const NAME_MAX = 128;
const DESCRIPTION_MAX = 2_000;
const HOST = /^(?:[A-Za-z0-9](?:[A-Za-z0-9.-]{0,251}[A-Za-z0-9])?|\[?[0-9A-Fa-f:.]+\]?)$/u;
export const SSL_MODES = ['default', 'disable', 'require', 'verify'] as const;
export const DEFAULT_PORTS: Record<ExternalEngine, number> = {
  postgresql: 5432,
  mysql: 3306,
  mariadb: 3306,
  oracle: 1521,
  sqlserver: 1433,
  db2: 50000,
  snowflake: 443,
};

/** Mêmes formes que `ExternalJdbc` (SNOWFLAKE_ACCOUNT, SNOWFLAKE_IDENTIFIER) : refus avant l'aller-retour. */
const SNOWFLAKE_ACCOUNT = /^[A-Za-z][A-Za-z0-9_-]*(?:\.[A-Za-z0-9_-]+)*$/u;
const SNOWFLAKE_IDENTIFIER = /^[A-Za-z_][A-Za-z0-9_$]{0,254}$/u;

const text = (value: unknown) => (typeof value === 'string' ? value.trim() : '');
const externalOf = (value: unknown): ExternalEngine | undefined =>
  EXTERNAL_ENGINES.find((engine) => engine === value);
/** Hébergement d'une base PostgreSQL, MySQL ou MariaDB : connexion à une base existante, ou base gérée. */
export const HOSTINGS = ['external', 'managed'] as const;
export const hasHostingChoice = (values: Record<string, unknown>) => isManagedEngine(values['engine']);
export const isManagedHosting = (values: Record<string, unknown>) =>
  hasHostingChoice(values) && values['hosting'] === 'managed';
/** Un Trino est toujours DÉDIÉ (ADR 0104) : déployé sur une infrastructure du locataire, jamais un schéma partagé. */
const isDedicatedTrino = (values: Record<string, unknown>) => values['engine'] === 'trino';
/** Ce qui se déploie sur une infrastructure : une base gérée ou un Trino dédié. */
export const needsInfrastructure = (values: Record<string, unknown>) =>
  isManagedHosting(values) || isDedicatedTrino(values);
const isExternal = (values: Record<string, unknown>) =>
  externalOf(values['engine']) !== undefined && !isManagedHosting(values);
const hasDatabase = (values: Record<string, unknown>) => isExternal(values) || isManagedHosting(values);
const isSnowflake = (values: Record<string, unknown>) => values['engine'] === 'snowflake';
/** Une base jointe par hôte et port (toutes sauf Snowflake, joint par son compte). */
const isHostBased = (values: Record<string, unknown>) => isExternal(values) && !isSnowflake(values);
const isKeyPair = (values: Record<string, unknown>) =>
  isSnowflake(values) && values['authentication'] === 'key_pair';
const usesPassword = (values: Record<string, unknown>) => isExternal(values) && !isKeyPair(values);

const nameSchema = z
  .custom<string>((value) => text(value) !== '', 'required')
  .refine((value) => text(value).length <= NAME_MAX, 'tooLong');
const descriptionSchema = z
  .unknown()
  .optional()
  .refine((value) => text(value).length <= DESCRIPTION_MAX, 'tooLong');

/** Index, dans le catalogue, de l'infrastructure choisie (son champ « type d'instance »). */
const chosenIndex = (catalog: ManagedCatalog, values: Record<string, unknown>) =>
  catalog.selectable.findIndex((infrastructure) => infrastructure.id === values['infrastructure']);

/** Le champ « type d'instance » visible : celui de l'infrastructure choisie (le premier à défaut). */
export const visibleInstanceField = (catalog: ManagedCatalog, values: Record<string, unknown>) =>
  instanceTypeField(Math.max(chosenIndex(catalog, values), 0));

/** Infrastructure et type d'instance : exigés d'une base gérée comme d'un Trino dédié. */
function refineInfrastructure(
  catalog: ManagedCatalog,
  values: Record<string, unknown>,
  context: z.RefinementCtx,
) {
  const index = chosenIndex(catalog, values);
  if (index < 0) {
    context.addIssue({ code: 'custom', path: ['infrastructure'], message: 'required' });
  } else {
    const field = instanceTypeField(index);
    const allowed = catalog.selectable[index]?.instanceTypes.map((option) => option.value) ?? [];
    if (!allowed.includes(text(values[field])))
      context.addIssue({ code: 'custom', path: [field], message: 'required' });
  }
}

function refineManaged(
  t: TFunction,
  catalog: ManagedCatalog,
  values: Record<string, unknown>,
  context: z.RefinementCtx,
) {
  refineInfrastructure(catalog, values, context);
  const size = text(values['storageSize']);
  if (size !== '' && !STORAGE_SIZE.test(size))
    context.addIssue({
      code: 'custom',
      path: ['storageSize'],
      message: t('managedWarehouse.errors.storageSize'),
    });
  const storageClass = text(values['storageClass']);
  if (storageClass === '') context.addIssue({ code: 'custom', path: ['storageClass'], message: 'required' });
  else if (!STORAGE_CLASS.test(storageClass))
    context.addIssue({
      code: 'custom',
      path: ['storageClass'],
      message: t('managedWarehouse.errors.storageClass'),
    });
  const database = text(values['database']);
  if (database === '') context.addIssue({ code: 'custom', path: ['database'], message: 'required' });
  else if (!DATABASE.test(database))
    context.addIssue({ code: 'custom', path: ['database'], message: t('managedWarehouse.errors.database') });
}

export function warehouseSchema(t: TFunction, catalog: ManagedCatalog = EMPTY_MANAGED_CATALOG) {
  return (
    z
      .object({
        name: nameSchema,
        description: descriptionSchema,
        engine: z.custom<string>(
          (value) => typeof value === 'string' && (WAREHOUSE_ENGINES as readonly string[]).includes(value),
          'required',
        ),
        host: z.unknown().optional(),
        port: z.unknown().optional(),
        database: z.unknown().optional(),
        schema: z.unknown().optional(),
        sslMode: z.unknown().optional(),
        account: z.unknown().optional(),
        computeWarehouse: z.unknown().optional(),
        role: z.unknown().optional(),
        authentication: z.unknown().optional(),
        username: z.unknown().optional(),
        password: z.unknown().optional(),
        privateKey: z.unknown().optional(),
        hosting: z.unknown().optional(),
        infrastructure: z.unknown().optional(),
        storageSize: z.unknown().optional(),
        storageClass: z.unknown().optional(),
        labels: labelsSchema,
      })
      // Les champs « type d'instance » (un par infrastructure) passent tels quels : `refineManaged` les juge.
      .catchall(z.unknown())
      .superRefine((values, context) => {
        if (isDedicatedTrino(values)) {
          refineInfrastructure(catalog, values, context);
          return;
        }
        if (isManagedHosting(values)) {
          refineManaged(t, catalog, values, context);
          return;
        }
        if (!isExternal(values)) return;
        if (isSnowflake(values)) {
          const account = text(values.account);
          if (account === '') context.addIssue({ code: 'custom', path: ['account'], message: 'required' });
          else if (account.length > 200 || !SNOWFLAKE_ACCOUNT.test(account))
            context.addIssue({
              code: 'custom',
              path: ['account'],
              message: t('warehouseManage.errors.account'),
            });
          for (const key of ['computeWarehouse', 'role'] as const) {
            const value = text(values[key]);
            if (value !== '' && !SNOWFLAKE_IDENTIFIER.test(value))
              context.addIssue({
                code: 'custom',
                path: [key],
                message: t('warehouseManage.errors.identifier'),
              });
          }
        } else {
          if (!HOST.test(text(values.host)))
            context.addIssue({ code: 'custom', path: ['host'], message: t('warehouseManage.errors.host') });
          const port = values.port;
          if (
            port !== undefined &&
            !(typeof port === 'number' && Number.isInteger(port) && port >= 1 && port <= 65535)
          )
            context.addIssue({ code: 'custom', path: ['port'], message: t('warehouseManage.errors.port') });
        }
        for (const key of ['database', 'username'] as const)
          if (text(values[key]) === '')
            context.addIssue({ code: 'custom', path: [key], message: 'required' });
        const secretKey = isKeyPair(values) ? 'privateKey' : 'password';
        const secret = values[secretKey];
        if (typeof secret !== 'string' || secret.trim() === '')
          context.addIssue({ code: 'custom', path: [secretKey], message: 'required' });
      })
  );
}

export const warehouseDefaults = (catalog: ManagedCatalog = EMPTY_MANAGED_CATALOG): FormValues => ({
  name: '',
  description: '',
  engine: 'trino',
  hosting: 'external',
  // Une seule infrastructure possible : elle est prise d'office.
  infrastructure: catalog.selectable.length === 1 ? (catalog.selectable[0]?.id ?? '') : '',
  storageSize: DEFAULT_STORAGE_SIZE,
  storageClass: DEFAULT_STORAGE_CLASS,
  ...Object.fromEntries(
    catalog.selectable.map((infrastructure, index) => [
      instanceTypeField(index),
      infrastructure.instanceTypes[0]?.value ?? '',
    ]),
  ),
  host: '',
  port: undefined,
  database: '',
  schema: '',
  sslMode: 'default',
  account: '',
  computeWarehouse: '',
  role: '',
  authentication: 'password',
  username: '',
  password: '',
  privateKey: '',
  labels: {},
});

/** Les infrastructures écartées et leur raison, dans l'aide du champ (une option de select ne se grise pas). */
function infrastructureHelp(t: TFunction, catalog: ManagedCatalog): string {
  const help = t('managedWarehouse.fields.infrastructureHelp');
  const lead = catalog.selectable.length === 0 ? `${t('managedWarehouse.fields.noInfrastructure')} ` : '';
  if (catalog.refused.length === 0) return `${lead}${help}`;
  const refused = catalog.refused
    .map((item) =>
      t('managedWarehouse.refusedItem', {
        name: item.name,
        reason: t(`managedWarehouse.refusals.${item.reason}`),
      }),
    )
    .join(' ; ');
  return `${lead}${help} ${t('managedWarehouse.refused', { list: refused })}`;
}

function managedFields(t: TFunction, catalog: ManagedCatalog): FieldSpec[] {
  return [
    {
      name: 'infrastructure',
      kind: 'select',
      label: t('managedWarehouse.fields.infrastructure'),
      description: infrastructureHelp(t, catalog),
      required: true,
      options: catalog.selectable.map((infrastructure) => ({
        value: infrastructure.id,
        label: t('managedWarehouse.infrastructureOption', {
          name: infrastructure.name,
          namespace: infrastructure.namespace,
        }),
      })),
      visibleWhen: needsInfrastructure,
      wide: true,
    },
    ...catalog.selectable.map((infrastructure, index): FieldSpec => ({
      name: instanceTypeField(index),
      kind: 'select',
      label: t('managedWarehouse.fields.instanceType'),
      description: t('managedWarehouse.fields.instanceTypeHelp', { name: infrastructure.name }),
      required: true,
      options: infrastructure.instanceTypes,
      visibleWhen: (values) =>
        needsInfrastructure(values) &&
        (values['infrastructure'] === infrastructure.id || (index === 0 && !values['infrastructure'])),
    })),
    {
      name: 'storageSize',
      kind: 'text',
      label: t('managedWarehouse.fields.storageSize'),
      description: t('managedWarehouse.fields.storageSizeHelp'),
      placeholder: DEFAULT_STORAGE_SIZE,
      visibleWhen: isManagedHosting,
    },
    {
      name: 'storageClass',
      kind: 'text',
      label: t('managedWarehouse.fields.storageClass'),
      description: t('managedWarehouse.fields.storageClassHelp'),
      required: true,
      placeholder: DEFAULT_STORAGE_CLASS,
      visibleWhen: isManagedHosting,
    },
  ];
}

export function warehouseFields(t: TFunction, catalog: ManagedCatalog = EMPTY_MANAGED_CATALOG): FieldSpec[] {
  return [
    {
      name: 'name',
      kind: 'text',
      label: t('warehouseManage.fields.name'),
      required: true,
      placeholder: 'conso-sql',
    },
    {
      name: 'engine',
      kind: 'select',
      label: t('warehouseManage.fields.engine'),
      description: t('warehouseManage.fields.engineHelp'),
      required: true,
      options: WAREHOUSE_ENGINES.map((engine) => ({
        value: engine,
        label: t(`warehouseManage.engineOptions.${engine}`),
      })),
    },
    {
      name: 'hosting',
      kind: 'select',
      label: t('managedWarehouse.fields.hosting'),
      description: t('managedWarehouse.fields.hostingHelp'),
      required: true,
      options: HOSTINGS.map((hosting) => ({
        value: hosting,
        label: t(`managedWarehouse.hostings.${hosting}`),
      })),
      visibleWhen: hasHostingChoice,
    },
    ...managedFields(t, catalog),
    {
      name: 'host',
      kind: 'text',
      label: t('warehouseManage.fields.host'),
      required: true,
      placeholder: 'pg.interne.example',
      visibleWhen: isHostBased,
    },
    {
      name: 'port',
      kind: 'number',
      label: t('warehouseManage.fields.port'),
      description: t('warehouseManage.fields.portHelp'),
      min: 1,
      max: 65535,
      visibleWhen: isHostBased,
    },
    {
      name: 'account',
      kind: 'text',
      label: t('warehouseManage.fields.account'),
      description: t('warehouseManage.fields.accountHelp'),
      required: true,
      placeholder: 'acme-prod',
      visibleWhen: isSnowflake,
    },
    {
      name: 'computeWarehouse',
      kind: 'text',
      label: t('warehouseManage.fields.computeWarehouse'),
      description: t('warehouseManage.fields.computeWarehouseHelp'),
      placeholder: 'COMPUTE_WH',
      visibleWhen: isSnowflake,
    },
    {
      name: 'role',
      kind: 'text',
      label: t('warehouseManage.fields.role'),
      description: t('warehouseManage.fields.roleHelp'),
      visibleWhen: isSnowflake,
    },
    {
      name: 'database',
      kind: 'text',
      label: t('warehouseManage.fields.database'),
      required: true,
      visibleWhen: hasDatabase,
    },
    { name: 'schema', kind: 'text', label: t('warehouseManage.fields.schema'), visibleWhen: isExternal },
    {
      name: 'sslMode',
      kind: 'select',
      label: t('warehouseManage.fields.sslMode'),
      options: SSL_MODES.map((mode) => ({ value: mode, label: t(`warehouseManage.sslModes.${mode}`) })),
      visibleWhen: isHostBased,
    },
    {
      name: 'authentication',
      kind: 'select',
      label: t('warehouseManage.fields.authentication'),
      options: SNOWFLAKE_AUTHENTICATIONS.map((mode) => ({
        value: mode,
        label: t(`warehouseManage.authentications.${mode}`),
      })),
      visibleWhen: isSnowflake,
    },
    {
      name: 'username',
      kind: 'text',
      label: t('warehouseManage.fields.username'),
      required: true,
      visibleWhen: isExternal,
    },
    {
      name: 'password',
      kind: 'secret',
      label: t('warehouseManage.fields.password'),
      required: true,
      visibleWhen: usesPassword,
    },
    {
      name: 'privateKey',
      kind: 'textfile',
      label: t('warehouseManage.fields.privateKey'),
      description: t('warehouseManage.fields.privateKeyHelp'),
      required: true,
      accept: '.p8,.pem,.key',
      visibleWhen: isKeyPair,
    },
    {
      name: 'description',
      kind: 'textarea',
      label: t('warehouseManage.fields.description'),
      rows: 2,
      wide: true,
    },
    labelsField(t, t('warehouseManage.fields.labels')),
  ];
}

export function toWarehousePayload(
  values: FormValues,
  catalog: ManagedCatalog = EMPTY_MANAGED_CATALOG,
): WarehouseInput {
  const description = text(values['description']);
  const labels = labelsPayload(values['labels']);
  const base = {
    name: text(values['name']),
    ...(description ? { description } : {}),
    ...(labels ? { labels } : {}),
  };
  const engine = externalOf(values['engine']);
  // ADR 0104 : un Trino géré porte TOUJOURS son infrastructure (Trino dédié) ; sans elle, le serveur répond 501.
  if (!engine)
    return {
      ...base,
      type: 'managed',
      infrastructure_id: text(values['infrastructure']),
      options: { type: 'trino', instance_type: text(values[visibleInstanceField(catalog, values)]) },
    };
  if (isManagedHosting(values) && isManagedEngine(engine)) {
    return {
      ...base,
      type: 'managed',
      infrastructure_id: text(values['infrastructure']),
      options: {
        type: engine,
        database: text(values['database']),
        instance_type: text(values[visibleInstanceField(catalog, values)]),
        storage_size: text(values['storageSize']) || DEFAULT_STORAGE_SIZE,
        storage_class: text(values['storageClass']),
      },
    };
  }
  const schema = text(values['schema']);
  const username = text(values['username']);
  const database = text(values['database']);
  if (engine === 'snowflake') {
    // Ni hôte, ni chiffrement : le serveur joint <compte>.snowflakecomputing.com en HTTPS vérifié.
    const keyPair = isKeyPair(values);
    const computeWarehouse = text(values['computeWarehouse']);
    const role = text(values['role']);
    const secret = values[keyPair ? 'privateKey' : 'password'];
    return {
      ...base,
      type: 'external',
      username,
      password: typeof secret === 'string' ? secret : '',
      options: {
        type: engine,
        account: text(values['account']),
        port: DEFAULT_PORTS.snowflake,
        database,
        ...(schema ? { schema } : {}),
        ...(computeWarehouse ? { warehouse: computeWarehouse } : {}),
        ...(role ? { role } : {}),
        authentication: keyPair ? 'key_pair' : 'password',
      },
    };
  }
  const sslMode = SSL_MODES.find((mode) => mode === values['sslMode']);
  return {
    ...base,
    type: 'external',
    username,
    password: typeof values['password'] === 'string' ? values['password'] : '',
    options: {
      type: engine,
      host: text(values['host']),
      port: typeof values['port'] === 'number' ? values['port'] : DEFAULT_PORTS[engine],
      database,
      ...(schema ? { schema } : {}),
      ...(sslMode && sslMode !== 'default' ? { ssl_mode: sslMode } : {}),
    },
  };
}

// --- définition ---------------------------------------------------------------------------

export function warehouseEditSchema() {
  return z.object({ name: nameSchema, description: descriptionSchema, labels: labelsSchema });
}

export const warehouseEditFields = (t: TFunction): FieldSpec[] => [
  { name: 'name', kind: 'text', label: t('warehouseManage.fields.name'), required: true },
  {
    name: 'description',
    kind: 'textarea',
    label: t('warehouseManage.fields.description'),
    rows: 2,
    wide: true,
  },
  labelsField(t, t('warehouseManage.fields.labels')),
];

export const warehouseEditValues = (warehouse: ContractDataWarehouse): FormValues => ({
  name: warehouse.name ?? '',
  description: warehouse.description ?? '',
  labels: labelsValue(warehouse.labels),
});

/** Objet COMPLET édité : une description ou des étiquettes vidées sont retirées, jamais `''` ni `{}`. */
export function toWarehouseEditPayload(
  warehouse: ContractDataWarehouse,
  values: FormValues,
): ContractDataWarehouse {
  const next: ContractDataWarehouse = { ...warehouse, name: text(values['name']) };
  const description = text(values['description']);
  if (description) next.description = description;
  else delete next.description;
  const labels = labelsPayload(values['labels']);
  if (labels) next.labels = labels;
  else delete next.labels;
  return next;
}
