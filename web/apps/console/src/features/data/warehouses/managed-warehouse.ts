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
 * Entrepôts GÉRÉS par graal (ADR 0100) : une base PostgreSQL, MySQL ou MariaDB déployée par graal-api
 * dans le namespace d'une infrastructure FIABLE et PRIVÉE au locataire (StatefulSet à une réplique,
 * volume persistant, Service, NetworkPolicy). Logique pure, testée par `managed-warehouse.test.ts`.
 *
 * Les règles d'infrastructure sont celles de `RelayedWorkloads.managedDatabaseRefusal` (backend) :
 *   - cible Kubernetes, sinon 400 `INFRASTRUCTURE_WORKLOAD_UNSUPPORTED` ;
 *   - `trusted` vrai (cible écrite par la plateforme) ;
 *   - `type: private` : la ligne appartient au locataire (`POST /infrastructures?private_tenant_id=`) ; une
 *     infrastructure globale ou partagée est refusée ;
 *   - un namespace propre (jamais celui des runs). La console ne connaît pas le nom du namespace des runs
 *     ni celui de la plateforme : ce refus-là vient du serveur, et il est affiché par son code.
 * La console ne propose QUE les infrastructures qui passent ; les autres sont nommées avec leur raison.
 */
export const MANAGED_ENGINES = ['postgresql', 'mysql', 'mariadb'] as const;
export type ManagedEngine = (typeof MANAGED_ENGINES)[number];

export const isManagedEngine = (value: unknown): value is ManagedEngine =>
  typeof value === 'string' && (MANAGED_ENGINES as readonly string[]).includes(value);

/** Un entrepôt PostgreSQL, MySQL ou MariaDB GÉRÉ — démarrable, arrêtable, volume à purger ou non. */
export const isManagedDatabase = (warehouse: ContractDataWarehouse | undefined): boolean =>
  warehouse?.type === 'managed' && isManagedEngine(warehouse.options?.type);

/** Défauts du serveur (`KubernetesManagedDatabaseSchedulerAdapter`) : volume de 10 Gio, base `graal`. */
export const DEFAULT_STORAGE_SIZE = '10Gi';
/** Suggestion seulement : la classe Ceph RBD du paved road. Le champ reste obligatoire (ADR 0100 §2, lot 1). */
export const DEFAULT_STORAGE_CLASS = 'csi-rbd-sc';
export const DEFAULT_DATABASE = 'graal';

/** Mêmes motifs que le serveur : refus avant l'aller-retour, le serveur reste le juge. */
export const STORAGE_SIZE = /^[1-9][0-9]{0,5}(Mi|Gi|Ti)$/u;
export const STORAGE_CLASS = /^[a-z0-9]([-a-z0-9.]{0,251}[a-z0-9])?$/u;
export const DATABASE = /^[A-Za-z0-9_]{1,63}$/u;

export type ManagedRefusal = 'notKubernetes' | 'untrusted' | 'shared' | 'noNamespace';

export type ManagedInfrastructure = {
  id: string;
  name: string;
  namespace: string;
  /** Types d'instance proposés : ceux qu'autorise l'infrastructure, à défaut tout le catalogue. */
  instanceTypes: { value: string; label: string }[];
};

export type ManagedCatalog = {
  selectable: ManagedInfrastructure[];
  refused: { id: string; name: string; reason: ManagedRefusal }[];
};

export const EMPTY_MANAGED_CATALOG: ManagedCatalog = { selectable: [], refused: [] };

/** La première raison de refus d'une infrastructure pour un entrepôt géré, ou `undefined`. */
export function managedRefusal(infrastructure: ContractInfrastructureFull): ManagedRefusal | undefined {
  if ((infrastructure.target?.type ?? '').toLowerCase() !== 'kubernetes') return 'notKubernetes';
  // `trusted` est toujours rendu par ce serveur (booléen primitif, vrai par défaut côté backend).
  if (infrastructure.trusted === false) return 'untrusted';
  if (infrastructure.type !== 'private') return 'shared';
  if (!infrastructure.target?.namespace?.trim()) return 'noNamespace';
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
 * Nom du champ « type d'instance » propre à une infrastructure : la liste dépend de l'infrastructure
 * choisie, et `FieldSpec.options` est statique — un champ par infrastructure, visible quand elle l'est.
 */
export const instanceTypeField = (index: number) => `instanceType_${index}`;

/** `host:port` d'un entrepôt, posé par le serveur pour une base gérée. */
export function connectionAddress(warehouse: ContractDataWarehouse | undefined): string | undefined {
  const host = warehouse?.options?.host;
  if (!host) return undefined;
  const port = warehouse?.options?.port;
  return typeof port === 'number' ? `${host}:${port}` : host;
}

/** Démarrer n'a de sens qu'arrêté (ou en échec, inconnu) ; arrêter, qu'en service ou en démarrage. */
export const canStart = (status: string | undefined) => !['running', 'starting'].includes(status ?? '');
export const canStop = (status: string | undefined) => status !== 'stopped';

/** Paramètre du serveur → champ du formulaire. */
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
 * Refus nommés de la création d'un entrepôt géré, rendus par leur code : un message traduit pour le
 * bandeau et, quand le serveur nomme le paramètre, l'erreur sur le champ. Le 501 `feature_disabled`
 * n'est pas traité ici : `ResourceForm` le dit déjà « fonction indisponible », sans rouge.
 *
 * `instanceField` : le champ « type d'instance » visible (il dépend de l'infrastructure choisie).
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
