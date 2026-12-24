// SPDX-License-Identifier: Apache-2.0
import type { ApiError } from '@graal/api';
import { useQuery } from '@tanstack/react-query';
import type { TFunction } from 'i18next';
import { graphsQuery, instanceTypesQuery } from '@/api/queries';
import type { FieldErrors, FieldOption, FieldSpec, FormValues } from '@/components/patterns';
import { librariesQuery } from '@/features/access/access-api';
import {
  connectionsQuery,
  isDatabaseType,
  type ContractConnection,
} from '@/features/data/connections/connection-api';
import { instanceTypeOptionLabel } from '@/lib/instance-type-format';
import {
  BINDING_ROLES,
  connectionBindingProblems,
  isBindableConnectionType,
  MAX_CONNECTION_BINDINGS,
} from './connection-bindings';
import {
  archiveOptions,
  beamFormProblems,
  BINDINGS_KEY,
  encodeBindings,
  SECRET_OPTION_KEY,
  sqoopFormProblems,
  type JobTypeCatalogs,
} from './job-types';
import type { JobType } from './types';

/**
 * Building blocks shared by the creation wizard (`job-wizard.tsx`) and a job's detail
 * (`job-detail-page.tsx`, `job-type-summary.tsx`): the selector catalogs, the cross rules
 * specific to a type, the display of a form value and the mask of a secret.
 */

/** What a secret displays: it is typed, it is never read back (recap, Summary). */
export const SECRET_MASK = '••••••••';

/**
 * The catalogs of the option selectors (`JobTypeCatalogs`): instance types, low-code graphs,
 * .zip archives of Libraries (SAS project). The relational connections of a Sqoop job are read
 * separately (`useSqoopConnections`), for that type only. `libraryOptions` feeds the Libraries field.
 */
export function useJobCatalogs(
  tenantId: string,
  {
    archive,
    graphs = true,
    libraries = true,
  }: { archive?: unknown; graphs?: boolean; libraries?: boolean } = {},
): { catalogs: JobTypeCatalogs; libraryOptions: FieldOption[] } {
  const instanceTypes = useQuery(instanceTypesQuery(tenantId));
  const graphList = useQuery({ ...graphsQuery(tenantId), enabled: graphs });
  const libraryList = useQuery({ ...librariesQuery(tenantId), enabled: libraries });
  // The files uploaded to Libraries: chosen by their name, sent by their key (FileLibrary.key).
  const libraryOptions: FieldOption[] = (libraryList.data ?? [])
    .filter((item): item is typeof item & { key: string } => Boolean(item.key))
    .map((item) => ({ value: item.key, label: item.filename ?? item.key }));
  return {
    libraryOptions,
    catalogs: {
      archives: archiveOptions(libraryOptions, archive),
      instanceTypes: (instanceTypes.data ?? [])
        .filter((item): item is typeof item & { id: string } => Boolean(item.id))
        .map((item) => ({ value: item.id, label: instanceTypeOptionLabel(item, item.id) })),
      graphs: (graphList.data?.items ?? [])
        .filter((item): item is typeof item & { id: string } => Boolean(item.id))
        .map((item) => ({ value: item.id, label: item.name ?? item.id })),
      connections: [],
    },
  };
}

/**
 * The project's RELATIONAL connections, as options of the "Project connection" selector of a Sqoop
 * job (ADR 0071). Requested for this type only: another job does not call `/connections`.
 * A rejected list (403, 501) leaves only the "none" choice, the old syntax.
 */
export function useSqoopConnections(tenantId: string, projectId: string, type: JobType): FieldOption[] {
  const connections = useQuery({
    ...connectionsQuery(tenantId, projectId),
    enabled: type === 'apachesqoop',
  });
  return (connections.data ?? [])
    .filter((item): item is typeof item & { id: string } => Boolean(item.id) && isDatabaseType(item.type))
    .map((item) => ({
      value: item.id,
      label: [item.name ?? item.id, item.type, item.database].filter(Boolean).join(' · '),
    }));
}

/**
 * The sources of the Hadoop exit types (ADR 0105: `hadoop-assess`, `hdfs-copy`, `iceberg-migration`,
 * `compare`): `http`, `hdfs` and `hive-metastore` connections of the project. Requested for these types only.
 */
export function useAssessConnections(
  tenantId: string,
  projectId: string,
  type: JobType,
): Pick<JobTypeCatalogs, 'httpConnections' | 'hdfsConnections' | 'metastoreConnections'> {
  const connections = useQuery({
    ...connectionsQuery(tenantId, projectId),
    enabled:
      type === 'hadoop-assess' || type === 'hdfs-copy' || type === 'iceberg-migration' || type === 'compare',
  });
  const ofType = (wanted: string): FieldOption[] =>
    (connections.data ?? [])
      .filter((item): item is typeof item & { id: string } => Boolean(item.id) && item.type === wanted)
      .map((item) => ({
        value: item.id,
        label: [item.name ?? item.id, item.base_url ?? item.host].filter(Boolean).join(' · '),
      }));
  return {
    httpConnections: ofType('http'),
    hdfsConnections: ofType('hdfs'),
    metastoreConnections: ofType('hive-metastore'),
  };
}

/**
 * ALL the project's connections, chosen by their name (`name · type`): `options.connections`, the
 * run's "Network connections" (field `dltConnections` when creating a dlt job, `networkConnections` when
 * editing any job). The query is that of the connections and references page (`connectionsQuery`).
 */
export function useProjectConnections(tenantId: string, projectId: string, enabled = true): FieldOption[] {
  const connections = useQuery({ ...connectionsQuery(tenantId, projectId), enabled });
  return (connections.data ?? [])
    .filter((item): item is ContractConnection & { id: string } => Boolean(item.id))
    .map((item) => ({ value: item.id, label: [item.name ?? item.id, item.type].filter(Boolean).join(' · ') }))
    .sort((a, b) => a.label.localeCompare(b.label));
}

/** The refusals of a Sqoop job (project connection or `--connect`), translated, attached to their field. */
export function sqoopIssues(t: TFunction, values: FormValues): { path: string; message: string }[] {
  return sqoopFormProblems(values).map(({ path, problem }) => ({
    path,
    message: t(`jobs.wizard.sqoop.${problem}`),
  }));
}

/** The refusals of a beam job (jar of a Java pipeline, file or module of a Python pipeline), translated. */
export function beamIssues(t: TFunction, values: FormValues): { path: string; message: string }[] {
  return beamFormProblems(values).map(({ path, problem }) => ({
    path,
    message: t(`jobs.wizard.beam.${problem}`),
  }));
}

/** A form value, readable on one line: option label, list, `key=value` pairs. */
export function displayValue(value: unknown, options: FieldOption[] | undefined): string {
  if (value === undefined || value === null) return '';
  if (Array.isArray(value))
    return value
      .map(String)
      .filter((item) => item.trim() !== '')
      .map((item) => options?.find((option) => option.value === item)?.label ?? item)
      .join(', ');
  if (typeof value === 'object')
    return Object.entries(value as Record<string, unknown>)
      .filter(([key]) => key.trim() !== '')
      .map(([key, item]) => `${key}=${String(item)}`)
      .join(', ');
  const text = String(value);
  return options?.find((option) => option.value === text)?.label ?? text;
}

/** Copy of `value` where any value stored under a secret key becomes `SECRET_MASK`. */
export function maskSecrets(value: unknown): unknown {
  if (Array.isArray(value)) return value.map(maskSecrets);
  if (typeof value !== 'object' || value === null) return value;
  return Object.fromEntries(
    Object.entries(value as Record<string, unknown>).map(([key, item]) => [
      key,
      SECRET_OPTION_KEY.test(key) && item !== undefined && item !== null && item !== ''
        ? SECRET_MASK
        : maskSecrets(item),
    ]),
  );
}

// --- bound connections (ADR 0109) ---------------------------------------------

/**
 * The project's connections a job can BIND (databases, `http`, `s3`), as field options, and the complete
 * list (cross rules: project connection, type, destination). A single query, that of the connections and
 * references page (`connectionsQuery`): naming a bound connection reads nothing again.
 * A rejected list (403, 501) leaves the bindings in place under their id; the server judges.
 */
export function useBindableConnections(
  tenantId: string,
  projectId: string,
  enabled = true,
): { options: FieldOption[]; connections: ContractConnection[] | undefined } {
  const connections = useQuery({ ...connectionsQuery(tenantId, projectId), enabled });
  return {
    connections: connections.data,
    options: (connections.data ?? [])
      .filter(
        (item): item is ContractConnection & { id: string } =>
          Boolean(item.id) && isBindableConnectionType(item.type),
      )
      .map((item) => ({ value: item.id, label: `${item.name ?? item.id} · ${item.type ?? ''}` })),
  };
}

/** The "Bound connections" field: one line per binding, connection + role + prefix. */
export function connectionBindingsField(
  t: TFunction,
  connections: FieldOption[],
  { continuous = false }: { continuous?: boolean } = {},
): FieldSpec {
  return {
    name: BINDINGS_KEY,
    kind: 'rows',
    label: t('connectionBindings.field'),
    description: continuous ? t('connectionBindings.continuousHelp') : t('connectionBindings.help'),
    max: MAX_CONNECTION_BINDINGS,
    columns: [
      {
        name: 'connection_id',
        label: t('connectionBindings.columns.connection'),
        kind: 'select',
        options: connections,
      },
      {
        name: 'role',
        label: t('connectionBindings.columns.role'),
        kind: 'select',
        initial: 'source',
        options: BINDING_ROLES.map((role) => ({ value: role, label: t(`connectionBindings.roles.${role}`) })),
      },
      {
        name: 'prefix',
        label: t('connectionBindings.columns.prefix'),
        kind: 'text',
        mono: true,
        placeholder: t('connectionBindings.prefixPlaceholder'),
      },
    ],
  };
}

/**
 * The refusals of the bindings (`ConnectionBindingRules`), translated, attached to the field: the first only
 * (a field only displays one message), which names the binding by its rank.
 */
export function bindingIssues(
  t: TFunction,
  values: FormValues,
  connections: ContractConnection[] | undefined,
): { path: string; message: string }[] {
  const bindings = encodeBindings(values[BINDINGS_KEY]) ?? [];
  const [first] = connectionBindingProblems(bindings, { connections, env: values['env'] });
  if (!first) return [];
  return [
    {
      path: BINDINGS_KEY,
      message: t(`connectionBindings.problems.${first.problem}`, {
        row: first.index + 1,
        detail: first.detail ?? '',
      }),
    },
  ];
}

/**
 * A 400 `JOB_INVALID` that names a binding (`connection_bindings[i]: …`): attached to the bindings field,
 * with the server's text (it names the permission, type or variable at fault).
 */
export function bindingServerErrors(error: ApiError): FieldErrors {
  if (error.status !== 400) return {};
  const body = (typeof error.body === 'object' && error.body !== null ? error.body : {}) as {
    message?: unknown;
    reason?: unknown;
  };
  const text = [body.reason, body.message].find(
    (item): item is string => typeof item === 'string' && item.includes('connection_bindings'),
  );
  return text ? { [BINDINGS_KEY]: text } : {};
}

/** The `errors` convention of the error body (`{field, message}[]`), for lack of a field level in the contract. */
export function listedFieldErrors(error: ApiError): FieldErrors {
  const body = (typeof error.body === 'object' && error.body !== null ? error.body : {}) as {
    errors?: unknown;
  };
  if (!Array.isArray(body.errors)) return {};
  return Object.fromEntries(
    (body.errors as { field?: unknown; message?: unknown }[])
      .filter((item) => typeof item.field === 'string' && typeof item.message === 'string')
      .map((item) => [String(item.field), String(item.message)]),
  );
}

/** A binding on one line (wizard recap): connection, role, prefix. */
export function bindingsText(t: TFunction, values: FormValues, connections: FieldOption[]): string {
  return (encodeBindings(values[BINDINGS_KEY]) ?? [])
    .map((binding) => {
      const name =
        connections.find((option) => option.value === binding.connection_id)?.label.split(' · ')[0] ??
        binding.connection_id;
      const role = BINDING_ROLES.includes(binding.role)
        ? t(`connectionBindings.roles.${binding.role}`)
        : binding.role;
      return `${name} (${role}, ${binding.prefix})`;
    })
    .join(' · ');
}
