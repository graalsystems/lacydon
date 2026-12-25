// SPDX-License-Identifier: Apache-2.0
import type { ApiError } from '@graal/api';
import type { TFunction } from 'i18next';
import type { FieldErrors } from '@/components/patterns';
import type {
  ContractInfrastructureFull,
  ContractInstanceTypeFull,
} from '@/features/admin/infrastructures/infrastructure-api';
import type { ContractDataWarehouse } from './warehouse-api';
import { instanceTypeOptionLabel } from '@/lib/instance-type-format';

/**
 * Warehouses MANAGED by graal (ADR 0100): a PostgreSQL, MySQL or MariaDB database deployed by graal-api
 * into the namespace of a TRUSTED infrastructure PRIVATE to the tenant (single-replica StatefulSet,
 * persistent volume, Service, NetworkPolicy). Pure logic, tested by `managed-warehouse.test.ts`.
 *
 * The infrastructure rules are those of `RelayedWorkloads.managedDatabaseRefusal` (backend):
 *   - Kubernetes target, otherwise 400 `INFRASTRUCTURE_WORKLOAD_UNSUPPORTED`;
 *   - `trusted` true (target written by the platform);
 *   - `type: private`: the row belongs to the tenant (`POST /infrastructures?private_tenant_id=`); a
 *     global or shared infrastructure is rejected;
 *   - an own namespace (never that of the runs). The console does not know the name of the runs
 *     namespace or of the platform's: that refusal comes from the server, and is displayed by its code.
 * The console ONLY offers the infrastructures that pass; the others are named with their reason.
 */
export const MANAGED_ENGINES = ['postgresql', 'mysql', 'mariadb'] as const;
export type ManagedEngine = (typeof MANAGED_ENGINES)[number];

export const isManagedEngine = (value: unknown): value is ManagedEngine =>
  typeof value === 'string' && (MANAGED_ENGINES as readonly string[]).includes(value);

/** A MANAGED PostgreSQL, MySQL or MariaDB warehouse — startable, stoppable, volume to purge or not. */
export const isManagedDatabase = (warehouse: ContractDataWarehouse | undefined): boolean =>
  warehouse?.type === 'managed' && isManagedEngine(warehouse.options?.type);

/** Server defaults (`KubernetesManagedDatabaseSchedulerAdapter`): 10 GiB volume, database `graal`. */
export const DEFAULT_STORAGE_SIZE = '10Gi';
/** Suggestion only: the paved road's Ceph RBD class. The field stays mandatory (ADR 0100 §2, lot 1). */
export const DEFAULT_STORAGE_CLASS = 'csi-rbd-sc';
export const DEFAULT_DATABASE = 'graal';

/** Same patterns as the server: refusal before the round trip, the server remains the judge. */
export const STORAGE_SIZE = /^[1-9][0-9]{0,5}(Mi|Gi|Ti)$/u;
export const STORAGE_CLASS = /^[a-z0-9]([-a-z0-9.]{0,251}[a-z0-9])?$/u;
export const DATABASE = /^[A-Za-z0-9_]{1,63}$/u;

export type ManagedRefusal = 'notKubernetes' | 'untrusted' | 'shared' | 'noNamespace';

export type ManagedInfrastructure = {
  id: string;
  name: string;
  namespace: string;
  /** Instance types offered: those the infrastructure allows, or failing that the whole catalog. */
  instanceTypes: { value: string; label: string }[];
};

export type ManagedCatalog = {
  selectable: ManagedInfrastructure[];
  refused: { id: string; name: string; reason: ManagedRefusal }[];
};

export const EMPTY_MANAGED_CATALOG: ManagedCatalog = { selectable: [], refused: [] };

/** The first reason an infrastructure is rejected for a managed warehouse, or `undefined`. */
export function managedRefusal(infrastructure: ContractInfrastructureFull): ManagedRefusal | undefined {
  // First, what every reader is told. A shared infrastructure is refused whatever it is made of.
  if (infrastructure.type !== 'private') return 'shared';
  // `trusted` is always returned by this server (primitive boolean, true by default on the backend side).
  if (infrastructure.trusted === false) return 'untrusted';
  // The API shows the target to the platform administrator only (`InfrastructureMixin`): when it is
  // absent nothing is known of it, the infrastructure is offered and the server judges.
  const target = infrastructure.target;
  if (!target) return undefined;
  if ((target.type ?? '').toLowerCase() !== 'kubernetes') return 'notKubernetes';
  if (!target.namespace?.trim()) return 'noNamespace';
  return undefined;
}

export function managedCatalog(
  infrastructures: ContractInfrastructureFull[] | undefined,
  instanceTypes: ContractInstanceTypeFull[] | undefined,
): ManagedCatalog {
  const known = new Map(
    (instanceTypes ?? [])
      .filter((type): type is ContractInstanceTypeFull & { id: string } => Boolean(type.id))
      .map((type) => [type.id, type]),
  );
  const catalog: ManagedCatalog = { selectable: [], refused: [] };
  for (const infrastructure of infrastructures ?? []) {
    if (!infrastructure.id) continue;
    const name = infrastructure.name?.trim() || infrastructure.id;
    const reason = managedRefusal(infrastructure);
    if (reason) {
      catalog.refused.push({ id: infrastructure.id, name, reason });
      continue;
    }
    const allowed = (infrastructure.allowed_instance_types ?? []).filter((id) => id.trim() !== '');
    const ids = allowed.length > 0 ? allowed : [...known.keys()];
    catalog.selectable.push({
      id: infrastructure.id,
      name,
      namespace: infrastructure.target?.namespace?.trim() ?? '',
      instanceTypes: ids.map((id) => ({ value: id, label: instanceTypeOptionLabel(known.get(id), id) })),
    });
  }
  return catalog;
}

/**
 * Name of the "instance type" field specific to an infrastructure: the list depends on the chosen
 * infrastructure, and `FieldSpec.options` is static — one field per infrastructure, visible when it is.
 */
export const instanceTypeField = (index: number) => `instanceType_${index}`;

/**
 * A DEDICATED Trino or Starburst, the mirror of `DataWarehouseEngines.isDedicatedSqlEngine`: managed, ON
 * an infrastructure, host set by the server. Without the host, a `trino` warehouse is only a schema of
 * the platform's Trino, which nobody starts nor stops.
 */
export const isDedicatedSqlEngine = (warehouse: ContractDataWarehouse | undefined): boolean =>
  warehouse?.type === 'managed' &&
  Boolean(warehouse.infrastructure_id?.trim()) &&
  ['trino', 'starburst'].includes(warehouse.options?.type ?? '') &&
  Boolean(warehouse.options?.host?.trim());

/** The only engine the server restarts (`POST …/rotate`). */
export const isDedicatedTrino = (warehouse: ContractDataWarehouse | undefined): boolean =>
  isDedicatedSqlEngine(warehouse) && warehouse?.options?.type === 'trino';

/** How long the page keeps reading after a restart: the old pod can still answer "running" for a moment. */
export const RESTART_WATCH_MS = 30_000;

/**
 * Delay before the next read of the warehouse, `false` for none: only while graal deploys it and it is
 * starting, or shortly after a restart (`watchUntil`). A warehouse at rest is not polled.
 */
export function statusPollInterval(
  warehouse: ContractDataWarehouse | undefined,
  watchUntil: number,
  now: number,
): number | false {
  const deployed = isManagedDatabase(warehouse) || isDedicatedSqlEngine(warehouse);
  const starting = deployed && warehouse?.status === 'starting';
  return starting || now < watchUntil ? 3_000 : false;
}

/** `host:port` of a warehouse, set by the server for a managed database or a dedicated engine. */
export function connectionAddress(warehouse: ContractDataWarehouse | undefined): string | undefined {
  const host = warehouse?.options?.host;
  if (!host) return undefined;
  const port = warehouse?.options?.port;
  return typeof port === 'number' ? `${host}:${port}` : host;
}

/** Start only makes sense when stopped (or failed, unknown); stop, only when running or starting. */
export const canStart = (status: string | undefined) => !['running', 'starting'].includes(status ?? '');
export const canStop = (status: string | undefined) => status !== 'stopped';

/** Server parameter → form field. */
const FIELD_OF_PARAMETER: Record<string, string> = {
  infrastructure_id: 'infrastructure',
  storage_size: 'storageSize',
  storage_class: 'storageClass',
  database: 'database',
  name: 'name',
};

const bodyText = (error: ApiError) => {
  const body = (typeof error.body === 'object' && error.body !== null ? error.body : {}) as {
    message?: unknown;
    reason?: unknown;
  };
  return [body.reason, body.message].filter((value): value is string => typeof value === 'string').join(' ');
};

/**
 * Explicit refusals of creating a managed warehouse, rendered by their code: a translated message for the
 * banner and, when the server names the parameter, the error on the field. The 501 `feature_disabled`
 * is not handled here: `ResourceForm` already says "feature unavailable", without red.
 *
 * `instanceField`: the visible "instance type" field (it depends on the chosen infrastructure).
 */
export function managedServerErrors(
  t: TFunction,
  error: ApiError,
  instanceField: string,
): { fields?: FieldErrors; message?: string } {
  const text = bodyText(error);
  const parameter = /\b(infrastructure_id|instance_type|storage_size|storage_class|database|name)\b/u.exec(
    text,
  )?.[1];
  const field = parameter === 'instance_type' ? instanceField : parameter && FIELD_OF_PARAMETER[parameter];
  switch (error.code) {
    case 'INFRASTRUCTURE_WORKLOAD_UNSUPPORTED':
      return {
        fields: { infrastructure: t('managedWarehouse.errors.workloadUnsupportedField') },
        message: t('managedWarehouse.errors.workloadUnsupported', { detail: text }),
      };
    case 'INFRASTRUCTURE_NOT_FOUND':
      return {
        fields: { infrastructure: t('managedWarehouse.errors.infrastructureNotFound') },
        message: t('managedWarehouse.errors.infrastructureNotFound'),
      };
    case 'MISSING_PARAMETER':
      return {
        ...(field ? { fields: { [field]: t('managedWarehouse.errors.missingField') } } : {}),
        message: t('managedWarehouse.errors.missing', { parameter: parameter ?? text }),
      };
    case 'WRONG_TYPE_PARAMETER':
    case 'DATAWAREHOUSE_INVALID':
      return {
        ...(field ? { fields: { [field]: t('managedWarehouse.errors.invalidField') } } : {}),
        message: t('managedWarehouse.errors.invalid', { detail: text }),
      };
    default:
      return {};
  }
}
