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
import { MODULE_ENGINE, WAREHOUSE_ENGINES } from './warehouse-model';
import { kindPort, moduleChoice, type ConnectionKind } from '../connections/connection-api';
import {
  builtinPortHelp,
  described,
  kindFields,
  kindNote,
  kindPortHelp,
  kindSslOptions,
} from '../connections/kind-fields';

/**
 * Forms of a SQL warehouse (porting README #74, legacy `data/datawarehouse/new`): creation and
 * definition. Pure, tested by `warehouse-forms.test.ts`.
 *
 * The legacy offered Starburst, Synapse, Snowflake… in a single radio form. Here, what the
 * backend serves: DEDICATED Trino (ADR 0104: no more platform Trino, a Trino is instantiated on a
 * tenant infrastructure — without it, 501 `datawarehouse.trino-platform`) and external databases, DB2 and
 * Snowflake included since ADR 0094. Starburst is cut (501 `datawarehouse.starburst`, debt 53).
 * Snowflake is described by its ACCOUNT (the server derives the host from it, port 443, always encrypted and
 * verified: no host, port or encryption to choose) and authenticates by password or by key
 * pair (the PEM private key is sent in `password`, sealed by the server, never read back).
 *
 * **Managed by graal (ADR 0100, 2026-10-28)**: for PostgreSQL, MySQL and MariaDB, the
 * "Managed by graal" hosting replaces the connection (host, port, account, password) with a deployment: a
 * trusted infrastructure private to the tenant (`managed-warehouse.ts`), an instance type of that
 * infrastructure, the size and class of the volume (Ceph RBD, never a local disk of the node), the name
 * of the database. Host, port and accounts are set by the server.
 */
/** Create a warehouse: `/datawarehouse/create` on the TENANT (`CommonActions.DATAWAREHOUSE_CREATE`). */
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

/** Same shapes as `ExternalJdbc` (SNOWFLAKE_ACCOUNT, SNOWFLAKE_IDENTIFIER): refusal before the round trip. */
const SNOWFLAKE_ACCOUNT = /^[A-Za-z][A-Za-z0-9_-]*(?:\.[A-Za-z0-9_-]+)*$/u;
const SNOWFLAKE_IDENTIFIER = /^[A-Za-z_][A-Za-z0-9_$]{0,254}$/u;

const text = (value: unknown) => (typeof value === 'string' ? value.trim() : '');
const externalOf = (value: unknown): ExternalEngine | undefined =>
  EXTERNAL_ENGINES.find((engine) => engine === value);
/** ADR 0140: a database kind of an add-on module, chosen as `module:<id>`. */
const isDeclared = (value: unknown) => typeof value === 'string' && value.startsWith(`${MODULE_ENGINE}:`);
const declaredOf = (value: unknown, kinds: readonly ConnectionKind[]) =>
  kinds.find((kind) => moduleChoice(kind.id) === value);
/** The kinds a warehouse can be created on. */
const warehouseKinds = (kinds: readonly ConnectionKind[]) =>
  kinds.filter((kind) => kind.uses?.includes('warehouse'));
/** Hosting of a PostgreSQL, MySQL or MariaDB database: connection to an existing database, or managed database. */
export const HOSTINGS = ['external', 'managed'] as const;
export const hasHostingChoice = (values: Record<string, unknown>) => isManagedEngine(values['engine']);
export const isManagedHosting = (values: Record<string, unknown>) =>
  hasHostingChoice(values) && values['hosting'] === 'managed';
/** A Trino is always DEDICATED (ADR 0104): deployed on a tenant infrastructure, never a shared schema. */
const isDedicatedTrino = (values: Record<string, unknown>) => values['engine'] === 'trino';
/** What is deployed on an infrastructure: a managed database or a dedicated Trino. */
export const needsInfrastructure = (values: Record<string, unknown>) =>
  isManagedHosting(values) || isDedicatedTrino(values);
const isExternal = (values: Record<string, unknown>) =>
  (externalOf(values['engine']) !== undefined || isDeclared(values['engine'])) && !isManagedHosting(values);
const hasDatabase = (values: Record<string, unknown>) => isExternal(values) || isManagedHosting(values);
const isSnowflake = (values: Record<string, unknown>) => values['engine'] === 'snowflake';
/** A database reached by host and port (all but Snowflake, reached by its account). */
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

/** Index, in the catalog, of the chosen infrastructure (its "instance type" field). */
const chosenIndex = (catalog: ManagedCatalog, values: Record<string, unknown>) =>
  catalog.selectable.findIndex((infrastructure) => infrastructure.id === values['infrastructure']);

/** The visible "instance type" field: that of the chosen infrastructure (the first one by default). */
export const visibleInstanceField = (catalog: ManagedCatalog, values: Record<string, unknown>) =>
  instanceTypeField(Math.max(chosenIndex(catalog, values), 0));

/** Infrastructure and instance type: required of a managed database as of a dedicated Trino. */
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

export function warehouseSchema(
  t: TFunction,
  catalog: ManagedCatalog = EMPTY_MANAGED_CATALOG,
  kinds: readonly ConnectionKind[] = [],
) {
  return (
    z
      .object({
        name: nameSchema,
        description: descriptionSchema,
        engine: z.custom<string>(
          (value) =>
            typeof value === 'string' &&
            ((WAREHOUSE_ENGINES as readonly string[]).includes(value) ||
              declaredOf(value, warehouseKinds(kinds)) !== undefined),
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
      // The "instance type" fields (one per infrastructure) pass as is: `refineManaged` judges them.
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
        const kind = declaredOf(values.engine, kinds);
        if (kind) {
          const mode = values.sslMode;
          const modes = (kind.ssl_modes ?? []).map((entry) => entry.mode);
          if (mode !== 'default' && !modes.some((known) => known === mode))
            context.addIssue({
              code: 'custom',
              path: ['sslMode'],
              message: t('connections.errors.kindSslMode', { modes: modes.join(', ') }),
            });
        }
        const databaseRequired = !kind || kind.database === 'required';
        for (const key of ['database', 'username'] as const)
          if ((key !== 'database' || databaseRequired) && text(values[key]) === '')
            context.addIssue({ code: 'custom', path: [key], message: 'required' });
        const secretKey = isKeyPair(values) ? 'privateKey' : 'password';
        const secret = values[secretKey];
        if (typeof secret !== 'string' || secret.trim() === '')
          context.addIssue({ code: 'custom', path: [secretKey], message: 'required' });
      })
  );
}

/** A kind whose driver this installation lacks can only be refused: why, or `undefined`. */
export function warehouseBlocked(
  t: TFunction,
  values: FormValues,
  kinds: readonly ConnectionKind[],
): string | undefined {
  const kind = declaredOf(values['engine'], kinds);
  return kind && kind.driver_present === false
    ? t('patterns.driverMissing', { database: kind.label })
    : undefined;
}

export const warehouseDefaults = (catalog: ManagedCatalog = EMPTY_MANAGED_CATALOG): FormValues => ({
  name: '',
  description: '',
  engine: 'trino',
  hosting: 'external',
  // Only one possible infrastructure: it is picked automatically.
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

/** The discarded infrastructures and their reason, in the field help (a select option cannot be greyed out). */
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
        label: infrastructure.namespace
          ? t('managedWarehouse.infrastructureOption', {
              name: infrastructure.name,
              namespace: infrastructure.namespace,
            })
          : infrastructure.name,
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

export function warehouseFields(
  t: TFunction,
  catalog: ManagedCatalog = EMPTY_MANAGED_CATALOG,
  kinds: readonly ConnectionKind[] = [],
): FieldSpec[] {
  /** ADR 0140: a declared kind brings its own version of these fields. */
  const ofKinds = (describe: (kind: ConnectionKind) => FieldSpec | undefined) =>
    kindFields(warehouseKinds(kinds), 'engine', describe);
  const engineField: FieldSpec = {
    name: 'engine',
    kind: 'select',
    label: t('warehouseManage.fields.engine'),
    required: true,
    options: [
      ...WAREHOUSE_ENGINES.map((engine) => ({
        value: engine,
        label: t(`warehouseManage.engineOptions.${engine}`),
      })),
      ...warehouseKinds(kinds).map((kind) => ({ value: moduleChoice(kind.id), label: kind.label })),
    ],
  };
  const portField: FieldSpec = {
    name: 'port',
    kind: 'number',
    label: t('warehouseManage.fields.port'),
    min: 1,
    max: 65535,
  };
  return [
    {
      name: 'name',
      kind: 'text',
      label: t('warehouseManage.fields.name'),
      required: true,
      placeholder: 'conso-sql',
    },
    {
      ...engineField,
      description: t('warehouseManage.fields.engineHelp'),
      visibleWhen: (values) => !isDeclared(values['engine']),
    },
    ...ofKinds((kind) => described(engineField, kindNote(t, kind))),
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
      placeholder: 'pg.internal.example',
      visibleWhen: isHostBased,
    },
    ...WAREHOUSE_ENGINES.flatMap((engine): FieldSpec[] =>
      isHostBased({ ...warehouseDefaults(), engine })
        ? [
            {
              ...portField,
              description: builtinPortHelp(t, engine, DEFAULT_PORTS[engine as ExternalEngine]),
              visibleWhen: (values) => values['engine'] === engine && isHostBased(values),
            },
          ]
        : [],
    ),
    ...ofKinds((kind) => described(portField, kindPortHelp(t, kind))),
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
      visibleWhen: (values) => hasDatabase(values) && !isDeclared(values['engine']),
    },
    ...ofKinds((kind) =>
      kind.database === 'none'
        ? undefined
        : {
            name: 'database',
            kind: 'text',
            label: t('warehouseManage.fields.database'),
            required: kind.database === 'required',
          },
    ),
    { name: 'schema', kind: 'text', label: t('warehouseManage.fields.schema'), visibleWhen: isExternal },
    {
      name: 'sslMode',
      kind: 'select',
      label: t('warehouseManage.fields.sslMode'),
      options: SSL_MODES.map((mode) => ({ value: mode, label: t(`warehouseManage.sslModes.${mode}`) })),
      visibleWhen: (values) => isHostBased(values) && !isDeclared(values['engine']),
    },
    ...ofKinds((kind) => ({
      name: 'sslMode',
      kind: 'select',
      label: t('warehouseManage.fields.sslMode'),
      options: kindSslOptions(t, kind),
    })),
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
      kind: 'secret',
      multiline: true,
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
  kinds: readonly ConnectionKind[] = [],
): WarehouseInput {
  const description = text(values['description']);
  const labels = labelsPayload(values['labels']);
  const base = {
    name: text(values['name']),
    ...(description ? { description } : {}),
    ...(labels ? { labels } : {}),
  };
  const kind = declaredOf(values['engine'], kinds);
  if (kind) {
    const mode = values['sslMode'];
    const port = typeof values['port'] === 'number' ? values['port'] : kindPort(kind, mode);
    const database = kind.database === 'none' ? '' : text(values['database']);
    const schema = text(values['schema']);
    const password = values['password'];
    return {
      ...base,
      type: 'external',
      username: text(values['username']),
      password: typeof password === 'string' ? password : '',
      options: {
        type: MODULE_ENGINE,
        kind: kind.id,
        host: text(values['host']),
        ...(port ? { port } : {}),
        ...(database ? { database } : {}),
        ...(schema ? { schema } : {}),
        ...(mode === 'disable' || mode === 'require' || mode === 'verify' ? { ssl_mode: mode } : {}),
      },
    };
  }
  const engine = externalOf(values['engine']);
  // ADR 0104: a managed Trino ALWAYS carries its infrastructure (dedicated Trino); without it, the server answers
  // 501.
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
    // No host, no encryption: the server reaches <account>.snowflakecomputing.com over verified HTTPS.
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

// --- definition ---------------------------------------------------------------------------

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

/** COMPLETE edited object: a cleared description or tags are removed, never `''` or `{}`. */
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
