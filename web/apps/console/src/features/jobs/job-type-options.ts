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
 * Briques partagées par l'assistant de création (`job-wizard.tsx`) et le détail d'un job
 * (`job-detail-page.tsx`, `job-type-summary.tsx`) : les catalogues des sélecteurs, les règles croisées
 * propres à un type, l'affichage d'une valeur de formulaire et le masque d'un secret.
 */

/** Ce qu'affiche un secret : il se saisit, il ne se relit jamais (récapitulatif, Résumé). */
export const SECRET_MASK = '••••••••';

/**
 * Les catalogues des sélecteurs d'options (`JobTypeCatalogs`) : types d'instance, graphes low-code,
 * archives .zip de Bibliothèques (projet SAS). Les connexions relationnelles d'un job Sqoop se lisent à
 * part (`useSqoopConnections`), pour ce type seulement. `libraryOptions` alimente le champ Bibliothèques.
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
  // Les fichiers déposés dans Bibliothèques : choisis par leur nom, envoyés par leur clé (FileLibrary.key).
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
 * Les connexions RELATIONNELLES du projet, en options du sélecteur « Connexion du projet » d'un job
 * Sqoop (ADR 0071). Demandées pour ce type seulement : un autre job n'appelle pas `/connections`.
 * Une liste refusée (403, 501) laisse le seul choix « aucune », l'ancienne syntaxe.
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
 * Les sources des types de la sortie d'Hadoop (ADR 0105 : `hadoop-assess`, `hdfs-copy`, `iceberg-migration`,
 * `compare`) : connexions `http`, `hdfs` et `hive-metastore` du projet. Demandées pour ces types seulement.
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
 * TOUTES les connexions du projet, choisies par leur nom (`name · type`) : `options.connections`, les
 * « Connexions réseau » du run (champ `dltConnections` à la création d'un job dlt, `networkConnections` à
 * l'édition de tout job). La requête est celle de la page des connexions et des références (`connectionsQuery`).
 */
export function useProjectConnections(tenantId: string, projectId: string, enabled = true): FieldOption[] {
  const connections = useQuery({ ...connectionsQuery(tenantId, projectId), enabled });
  return (connections.data ?? [])
    .filter((item): item is ContractConnection & { id: string } => Boolean(item.id))
    .map((item) => ({ value: item.id, label: [item.name ?? item.id, item.type].filter(Boolean).join(' · ') }))
    .sort((a, b) => a.label.localeCompare(b.label));
}

/** Les refus d'un job Sqoop (connexion du projet ou `--connect`), traduits, rapportés à leur champ. */
export function sqoopIssues(t: TFunction, values: FormValues): { path: string; message: string }[] {
  return sqoopFormProblems(values).map(({ path, problem }) => ({
    path,
    message: t(`jobs.wizard.sqoop.${problem}`),
  }));
}

/** Les refus d'un job beam (jar d'un pipeline Java, fichier ou module d'un pipeline Python), traduits. */
export function beamIssues(t: TFunction, values: FormValues): { path: string; message: string }[] {
  return beamFormProblems(values).map(({ path, problem }) => ({
    path,
    message: t(`jobs.wizard.beam.${problem}`),
  }));
}

/** Une valeur de formulaire, lisible sur une ligne : libellé de l'option, liste, paires `clé=valeur`. */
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

/** Copie de `value` où toute valeur rangée sous une clé secrète devient `SECRET_MASK`. */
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

// --- connexions liées (ADR 0109) ----------------------------------------------

/**
 * Les connexions du projet qu'un job peut LIER (bases, `http`, `s3`), en options du champ, et la liste
 * complète (règles croisées : connexion du projet, type, destination). Une seule requête, celle de la page
 * des connexions et des références (`connectionsQuery`) : nommer une connexion liée ne relit rien.
 * Une liste refusée (403, 501) laisse les liaisons en place sous leur identifiant ; le serveur juge.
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

/** Le champ « Connexions liées » : une ligne par liaison, connexion + rôle + préfixe. */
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
 * Les refus des liaisons (`ConnectionBindingRules`), traduits, rapportés au champ : le premier seulement
 * (un champ n'affiche qu'un message), qui nomme la liaison par son rang.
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
 * Un 400 `JOB_INVALID` qui nomme une liaison (`connection_bindings[i]: …`) : rapporté au champ des liaisons,
 * avec le texte du serveur (il nomme le droit, le type ou la variable en cause).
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

/** La convention `errors` du corps d'erreur (`{field, message}[]`), à défaut de niveau champ au contrat. */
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

/** Une liaison sur une ligne (récapitulatif de l'assistant) : connexion, rôle, préfixe. */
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
