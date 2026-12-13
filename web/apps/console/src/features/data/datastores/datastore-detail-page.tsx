// SPDX-License-Identifier: Apache-2.0
import type { ApiError } from '@graal/api';
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import { InfoIcon } from 'lucide-react';
import { useMemo } from 'react';
import { useTranslation } from 'react-i18next';
import { toast } from 'sonner';
import { z } from 'zod';
import {
  asPage,
  classifyError,
  errorDetail,
  labelsField,
  labelsPayload,
  labelsSchema,
  labelsValue,
  LogViewer,
  ResourceDetailPage,
  ResourceForm,
  ResourceListPage,
  ResourceState,
  type DetailTab,
  type FormValues,
  type ListColumn,
  type LogLine,
} from '@/components/patterns';
import { CodeBlock } from '@/components/ui/code-block';
import { EntityRef } from '@/features/references/entity-ref';
import { DefinitionList, DefinitionRow, LabelChips } from '../definition';
import { formatDate } from '../format';
import {
  datastoreEnginesQuery,
  datastoreInspectQuery,
  datastoreKeys,
  datastoreLogsQuery,
  datastoreQuery,
  patchDataStore,
  type ContractDataStore,
  type ContractDataStoreEndpoint,
  type ContractInspectedObject,
} from './datastore-api';
import { DataStoreDeleteAction, DataStorePowerActions } from './datastore-actions';
import {
  accessSchema,
  ecphoriaAccessFields,
  ECPHORIA_SECRETS,
  FINGERPRINT_COMMAND,
  formatPodLabels,
  accessValues,
  toAccessPayload,
} from './ecphoria-options';
import { replicationFields, scaleSchema, scaleValues, toScalePayload } from './datastore-forms';
import { datastoreFamily, editionOf, replicationBounds, serverDetail, serverField } from './datastore-model';
import { isDataStoreTab, type DataStoreTab } from './datastore-tabs';
import { DataStoreStatusBadge, EngineLabel } from './datastore-ui';

/**
 * Magasin géré — détail (ADR 0120). Six onglets, chacun sur une opération du contrat :
 *   - Résumé (`findDataStoreById`) : moteur, édition, état, version, infrastructure, type d'instance, volume,
 *     réplication, projet, CONNEXION gérée liée (ADR 0108 : celle que les jobs du projet lient), propriétaire ;
 *   - Accès : les adresses (`endpoints`, dans le cluster seulement) et le certificat auto-signé à épingler ;
 *   - Réplication : mise à l'échelle par `PATCH` de `replication.replicas` (JSON Patch), bornée par la politique
 *     effective ; une descente répond 501 `datastore.scale-down` tant qu'elle n'est pas prouvée (non proposée
 *     quand le moteur ne sait pas descendre) ;
 *   - Journal (`getDataStoreLogs`), Contenu (`inspectDataStore` : collections, index ou labels), Définition (nom,
 *     description, étiquettes).
 * Démarrer / Arrêter et Supprimer (volumes gardés, ou `purge=true` après saisie du nom) en tête.
 * Tant qu'il démarre, la fiche est relue toutes les 3 s.
 */
export function DataStoreDetailPage({
  tenantId,
  datastoreId,
  tab,
  onTabChange,
}: {
  tenantId: string;
  datastoreId: string;
  tab: DataStoreTab;
  onTabChange: (tab: DataStoreTab) => void;
}) {
  const { t } = useTranslation();
  const queryClient = useQueryClient();
  const store = useQuery({
    ...datastoreQuery(tenantId, datastoreId),
    refetchInterval: (query) => (query.state.data?.status === 'starting' ? 3_000 : false),
  });
  const data = store.data;
  const resource = { type: 'datastore', id: datastoreId };
  const save = useMutation({
    mutationFn: (operations: Parameters<typeof patchDataStore>[1]) => patchDataStore(datastoreId, operations),
    onSuccess: async (saved) => {
      toast.success(t('datastores.detail.saved'));
      queryClient.setQueryData(datastoreKeys.datastore(tenantId, datastoreId), saved);
      await queryClient.invalidateQueries({ queryKey: datastoreKeys.all(tenantId) });
    },
  });

  const tabs: DetailTab[] = [
    {
      id: 'summary',
      label: t('datastores.detail.tabs.summary'),
      content: () => <SummaryTab tenantId={tenantId} store={data} datastoreId={datastoreId} />,
    },
    {
      id: 'access',
      label: t('datastores.detail.tabs.access'),
      content: () => <AccessTab store={data} />,
    },
    ...(data?.engine === 'ecphoria'
      ? [
          {
            id: 'clients',
            label: t('datastores.detail.tabs.clients'),
            permission: '/datastore/edit',
            resource,
            content: () => <ClientsTab store={data} onPatch={(operations) => save.mutateAsync(operations)} />,
          } satisfies DetailTab,
        ]
      : []),
    {
      id: 'scale',
      label: t('datastores.detail.tabs.scale'),
      permission: '/datastore/edit',
      resource,
      content: () =>
        data ? (
          <ScaleTab tenantId={tenantId} store={data} onPatch={(operations) => save.mutateAsync(operations)} />
        ) : null,
    },
    {
      id: 'logs',
      label: t('datastores.detail.tabs.logs'),
      content: () => <LogsTab tenantId={tenantId} datastoreId={datastoreId} />,
    },
    {
      id: 'inspect',
      label: t('datastores.detail.tabs.inspect'),
      content: () => <InspectTab tenantId={tenantId} datastoreId={datastoreId} />,
    },
    {
      id: 'definition',
      label: t('datastores.detail.tabs.definition'),
      permission: '/datastore/edit',
      resource,
      content: () =>
        data ? (
          <div className="max-w-3xl">
            <ResourceForm
              key={data.updated ?? ''}
              mode="edit"
              original={data}
              schema={definitionSchema}
              fields={[
                { name: 'name', kind: 'text', label: t('datastores.form.fields.name'), required: true },
                {
                  name: 'description',
                  kind: 'textarea',
                  label: t('datastores.form.fields.description'),
                  rows: 2,
                  wide: true,
                },
                labelsField(t, t('datastores.form.fields.labels')),
              ]}
              initialValues={definitionValues(data)}
              toPayload={(values) => toDefinitionPayload(data, values)}
              onPatch={(operations) => save.mutateAsync(operations)}
              testId="datastore-definition"
            />
          </div>
        ) : null,
    },
  ];

  return (
    <ResourceDetailPage
      title={data?.name ?? datastoreId}
      description={
        data ? (
          <span className="inline-flex flex-wrap items-center gap-2">
            <EngineLabel engine={data.engine} />
            <span>·</span>
            <span>{t(`datastores.families.${datastoreFamily(data)}`)}</span>
            {data.version && <span className="font-mono text-xs">{data.version}</span>}
          </span>
        ) : undefined
      }
      status={data ? <DataStoreStatusBadge status={data.status} /> : undefined}
      backTo={`/${tenantId}/datastores`}
      backLabel={t('datastores.title')}
      state={{ isPending: store.isPending, error: store.error, found: !store.isSuccess || Boolean(data?.id) }}
      tabs={tabs}
      activeTab={tab}
      onTabChange={(next) => onTabChange(isDataStoreTab(next) ? next : 'summary')}
      actions={
        data ? (
          <>
            <DataStorePowerActions tenantId={tenantId} store={data} />
            <DataStoreDeleteAction tenantId={tenantId} store={data} />
          </>
        ) : undefined
      }
      testId="datastore-detail"
    />
  );
}

const text = (value: unknown) => (typeof value === 'string' ? value.trim() : '');
const definitionSchema = z.object({
  name: z
    .custom<string>((value) => text(value) !== '', 'required')
    .refine((value) => text(value).length <= 255, 'tooLong'),
  description: z.unknown().optional(),
  labels: labelsSchema,
});
const definitionValues = (store: ContractDataStore): FormValues => ({
  name: store.name ?? '',
  description: store.description ?? '',
  labels: labelsValue(store.labels),
});
/** Objet COMPLET édité : une description ou des étiquettes vidées sont retirées, jamais `''` ni `{}`. */
function toDefinitionPayload(store: ContractDataStore, values: FormValues): ContractDataStore {
  const next: ContractDataStore = { ...store, name: text(values['name']) };
  const description = text(values['description']);
  if (description) next.description = description;
  else delete next.description;
  const labels = labelsPayload(values['labels']);
  if (labels) next.labels = labels;
  else delete next.labels;
  return next;
}

function SummaryTab({
  tenantId,
  store,
  datastoreId,
}: {
  tenantId: string;
  store: ContractDataStore | undefined;
  datastoreId: string;
}) {
  const { t, i18n } = useTranslation();
  const edition = editionOf(store);
  return (
    <div className="space-y-4">
      <DefinitionList testId="datastore-summary">
        <DefinitionRow label={t('datastores.detail.identifier')}>
          <span className="font-mono text-xs text-muted-foreground">{store?.id ?? datastoreId}</span>
        </DefinitionRow>
        <DefinitionRow label={t('datastores.form.fields.engine')}>
          <EngineLabel engine={store?.engine} />
        </DefinitionRow>
        {edition && (
          <DefinitionRow label={t('datastores.form.fields.edition')}>
            {t(`datastores.editions.${edition}`)}
          </DefinitionRow>
        )}
        <DefinitionRow label={t('datastores.columns.status')}>
          <DataStoreStatusBadge status={store?.status} />
        </DefinitionRow>
        <DefinitionRow label={t('datastores.detail.version')}>
          <span className="font-mono text-xs">{store?.version ?? '—'}</span>
        </DefinitionRow>
        <DefinitionRow label={t('datastores.columns.replication')}>
          <span data-testid="datastore-replication">
            {t('datastores.replicationLong', {
              replicas: store?.replication?.replicas ?? 1,
              copies: store?.replication?.copies ?? 1,
            })}
          </span>
        </DefinitionRow>
        <DefinitionRow label={t('datastores.detail.connection')}>
          {/* ADR 0108 : la connexion gérée que graal a créée pour ce magasin, dans son projet. */}
          <span data-testid="datastore-connection">
            <EntityRef
              tenantId={tenantId}
              kind="connection"
              id={store?.connection_id}
              scope={{ projectId: store?.project_id }}
              empty={t('datastores.detail.noConnection')}
            />
          </span>
        </DefinitionRow>
        <DefinitionRow label={t('datastores.form.fields.project')}>
          <EntityRef tenantId={tenantId} kind="project" id={store?.project_id} />
        </DefinitionRow>
        <DefinitionRow label={t('datastores.form.fields.infrastructure')}>
          <EntityRef tenantId={tenantId} kind="infrastructure" id={store?.infrastructure_id} />
        </DefinitionRow>
        <DefinitionRow label={t('datastores.form.fields.instanceType')}>
          <EntityRef tenantId={tenantId} kind="instanceType" id={store?.instance_type} />
        </DefinitionRow>
        <DefinitionRow label={t('datastores.form.fields.storageSize')}>
          <span className="font-mono text-xs">{store?.storage_size ?? '—'}</span>
        </DefinitionRow>
        <DefinitionRow label={t('datastores.form.fields.storageClass')}>
          <span className="font-mono text-xs">{store?.storage_class ?? '—'}</span>
        </DefinitionRow>
        {store?.engine === 'ecphoria' && <EcphoriaSummaryRows store={store} />}
        {store?.options?.replication_factor !== undefined && (
          <DefinitionRow label={t('datastores.detail.replicationFactor')}>
            <span className="tabular-nums">{store.options.replication_factor}</span>
          </DefinitionRow>
        )}
        <DefinitionRow label={t('datastores.detail.owner')}>
          <EntityRef tenantId={tenantId} kind="principal" id={store?.owner} />
        </DefinitionRow>
        <DefinitionRow label={t('datastores.form.fields.description')}>
          <span className="text-muted-foreground">{store?.description ?? '—'}</span>
        </DefinitionRow>
        <DefinitionRow label={t('datastores.form.fields.labels')}>
          <LabelChips labels={store?.labels} />
        </DefinitionRow>
        <DefinitionRow label={t('datastores.detail.created')}>
          {formatDate(store?.created, i18n.language)}
        </DefinitionRow>
        <DefinitionRow label={t('datastores.detail.updated')}>
          {formatDate(store?.updated, i18n.language)}
        </DefinitionRow>
      </DefinitionList>
      <p className="max-w-2xl text-2xs text-muted-foreground">
        {t(
          edition === 'community'
            ? 'datastores.detail.credentialsNoteCommunity'
            : 'datastores.detail.credentialsNote',
        )}
      </p>
    </div>
  );
}

function EcphoriaSummaryRows({ store }: { store: ContractDataStore }) {
  const { t } = useTranslation();
  const embedding = store.options?.embedding;
  const provider = embedding?.provider ?? 'none';
  return (
    <>
      <DefinitionRow label={t('datastores.ecphoria.fields.provider')}>
        <span data-testid="datastore-ecphoria-provider">
          {t(`datastores.ecphoria.providers.${provider}`)}
          {embedding?.model ? ` · ${embedding.model}` : ''}
          {embedding?.dimension ? ` · ${embedding.dimension}` : ''}
        </span>
      </DefinitionRow>
      <DefinitionRow label={t('datastores.ecphoria.fields.lexical')}>
        {t(`datastores.ecphoria.lexicalProfiles.${store.options?.lexical_profile ?? 'default'}`)}
      </DefinitionRow>
    </>
  );
}

/**
 * Les secrets d'un magasin Ecphoria, par leur NOM seulement (jamais leur valeur) : ce qu'un job peut lier
 * (clé en lecture seule : rôle « source » ; clé d'écriture : rôle « destination ») et ce qui reste à la
 * plateforme (administration). Puis les clés et clients externes DÉCLARÉS, en lecture seule ici.
 */
function EcphoriaSecrets({ store }: { store: ContractDataStore }) {
  const { t } = useTranslation();
  const keys = store.options?.client_keys ?? [];
  const clients = store.options?.external_clients ?? [];
  return (
    <section className="space-y-3" aria-labelledby="datastore-secrets-title" data-testid="datastore-secrets">
      <h3 id="datastore-secrets-title" className="text-caption text-muted-foreground uppercase">
        {t('datastores.ecphoria.secrets.title')}
      </h3>
      <p className="max-w-2xl text-2xs text-muted-foreground">{t('datastores.ecphoria.secrets.help')}</p>
      <ul className="space-y-1 text-control">
        {ECPHORIA_SECRETS.map((secret) => (
          <li
            key={secret.name}
            className="flex flex-wrap items-baseline gap-x-3"
            data-testid={`datastore-secret-${secret.name}`}
          >
            <span className="font-mono text-xs">{secret.name}</span>
            <span className="text-2xs text-muted-foreground">
              {t(`datastores.ecphoria.secrets.${secret.mode}`)}
            </span>
          </li>
        ))}
      </ul>
      <h3 className="text-caption text-muted-foreground uppercase">
        {t('datastores.ecphoria.fields.clientKeys')}
      </h3>
      {keys.length === 0 ? (
        <p className="text-2xs text-muted-foreground">{t('datastores.ecphoria.noKeys')}</p>
      ) : (
        <ul className="space-y-1 text-control" data-testid="datastore-declared-keys">
          {keys.map((key) => (
            <li key={key.name} className="flex flex-wrap items-baseline gap-x-3">
              <span className="font-mono text-xs">{key.name}</span>
              <span className="text-2xs text-muted-foreground">
                {t(`datastores.ecphoria.roles.${key.role}`)}
              </span>
              <span className="font-mono text-2xs text-muted-foreground">{key.sha256.slice(0, 12)}…</span>
            </li>
          ))}
        </ul>
      )}
      <h3 className="text-caption text-muted-foreground uppercase">
        {t('datastores.ecphoria.fields.externalClients')}
      </h3>
      {clients.length === 0 ? (
        <p className="text-2xs text-muted-foreground">{t('datastores.ecphoria.noClients')}</p>
      ) : (
        <ul className="space-y-1 text-control" data-testid="datastore-declared-clients">
          {clients.map((client) => (
            <li
              key={`${client.namespace}/${formatPodLabels(client.pod_labels)}`}
              className="flex flex-wrap items-baseline gap-x-3"
            >
              <span className="font-mono text-xs">{client.namespace}</span>
              <span className="font-mono text-2xs text-muted-foreground">
                {formatPodLabels(client.pod_labels)}
              </span>
            </li>
          ))}
        </ul>
      )}
    </section>
  );
}

/**
 * Clés et clients externes d'un magasin Ecphoria : `PATCH` de `/options/client_keys` et
 * `/options/external_clients` (JSON Patch). Le serveur re-rend le Secret des clés et la NetworkPolicy et
 * redémarre les pods (une fois) ; un `PATCH` identique ne redémarre rien. L'index (fournisseur de vecteurs,
 * profil lexical) ne se change pas : 400 `DATASTORE_OPTIONS_IMMUTABLE`, dit ici avec sa raison.
 */
function ClientsTab({
  store,
  onPatch,
}: {
  store: ContractDataStore;
  onPatch: (operations: Parameters<typeof patchDataStore>[1]) => Promise<unknown>;
}) {
  const { t } = useTranslation();
  return (
    <div className="max-w-3xl space-y-3">
      <ResourceForm
        key={store.updated ?? ''}
        mode="edit"
        original={store}
        schema={accessSchema(t)}
        fields={ecphoriaAccessFields(t)}
        initialValues={accessValues(store)}
        toPayload={(values) => toAccessPayload(store, values)}
        onPatch={onPatch}
        submitLabel={t('datastores.ecphoria.save')}
        mapServerError={(error: ApiError) => {
          const field = serverField(error, 'replicas');
          return {
            ...(field ? { fields: { [field]: t('datastores.form.errors.server') } } : {}),
            message:
              error.code === 'DATASTORE_OPTIONS_IMMUTABLE'
                ? `${t('datastores.ecphoria.immutable')} ${serverDetail(error)}`
                : serverDetail(error),
          };
        }}
        testId="datastore-clients"
      />
      <p
        className="flex items-start gap-2 text-2xs text-muted-foreground"
        data-testid="datastore-clients-note"
      >
        <InfoIcon className="mt-0.5 size-3.5 shrink-0" aria-hidden />
        {t('datastores.ecphoria.restartNote')}
      </p>
      <p className="flex items-start gap-2 text-2xs text-muted-foreground">
        <InfoIcon className="mt-0.5 size-3.5 shrink-0" aria-hidden />
        {t('datastores.ecphoria.fingerprintHelp', { command: FINGERPRINT_COMMAND })}
      </p>
    </div>
  );
}

function AccessTab({ store }: { store: ContractDataStore | undefined }) {
  const { t } = useTranslation();
  const endpoints = store?.endpoints ?? [];
  const columns: ListColumn<ContractDataStoreEndpoint>[] = [
    {
      id: 'name',
      header: t('datastores.endpoints.name'),
      sortValue: (endpoint) => endpoint.name ?? '',
      cell: (endpoint) => <span className="font-mono text-xs">{endpoint.name ?? '—'}</span>,
    },
    {
      id: 'protocol',
      header: t('datastores.endpoints.protocol'),
      cell: (endpoint) => <span className="text-muted-foreground">{endpoint.protocol ?? '—'}</span>,
    },
    {
      id: 'address',
      header: t('datastores.endpoints.address'),
      cell: (endpoint) => (
        <span className="font-mono text-xs select-all">
          {endpoint.host ?? '—'}
          {typeof endpoint.port === 'number' ? `:${endpoint.port}` : ''}
        </span>
      ),
    },
    {
      id: 'url',
      header: t('datastores.endpoints.url'),
      cell: (endpoint) => <span className="font-mono text-xs select-all">{endpoint.url ?? '—'}</span>,
    },
  ];
  return (
    <div className="space-y-5">
      <ResourceListPage<ContractDataStoreEndpoint>
        title={t('datastores.endpoints.title')}
        description={t('datastores.endpoints.description')}
        state={{ isPending: !store, error: null, data: asPage(endpoints) }}
        columns={columns}
        rowKey={(endpoint) => `${endpoint.name ?? ''}:${endpoint.port ?? ''}`}
        defaultSort={{ columnId: 'name', direction: 'asc' }}
        pagination={{ mode: 'client', size: 20 }}
        empty={{
          title: t('datastores.endpoints.empty.title'),
          description: t('datastores.endpoints.empty.description'),
        }}
        testId="datastore-endpoints"
      />
      {store?.engine === 'ecphoria' && <EcphoriaSecrets store={store} />}
      <section className="space-y-2" aria-labelledby="datastore-certificate-title">
        <h3 id="datastore-certificate-title" className="text-caption text-muted-foreground uppercase">
          {t('datastores.certificate.title')}
        </h3>
        <p className="max-w-2xl text-2xs text-muted-foreground">{t('datastores.certificate.help')}</p>
        {store?.tls_certificate ? (
          <CodeBlock
            code={store.tls_certificate}
            label={t('datastores.certificate.label')}
            wrap
            maxHeight="max-h-64"
            data-testid="datastore-certificate"
          />
        ) : (
          <ResourceState kind="empty" description={t('datastores.certificate.none')} />
        )}
      </section>
    </div>
  );
}

/**
 * Mise à l'échelle : `PATCH` JSON Patch (`/replication/replicas`, `/replication/copies`). Les valeurs
 * proposées sont celles de la politique EFFECTIVE (`GET /datastore-engines`) ; quand le moteur ne sait pas
 * descendre (`capability.scale_down` faux — lot 9 de l'ADR), seules les valeurs ≥ réplicas en place.
 */
function ScaleTab({
  tenantId,
  store,
  onPatch,
}: {
  tenantId: string;
  store: ContractDataStore;
  onPatch: (operations: Parameters<typeof patchDataStore>[1]) => Promise<unknown>;
}) {
  const { t } = useTranslation();
  const engines = useQuery(datastoreEnginesQuery(tenantId));
  const policy = engines.data?.find((item) => item.engine === store.engine);
  const current = store.replication?.replicas ?? 1;
  const bounds = useMemo(() => {
    const effective = replicationBounds(policy, editionOf(store));
    const scaleDown = policy?.capability?.scale_down === true;
    return scaleDown
      ? effective
      : { ...effective, min: Math.max(effective.min, Math.min(current, effective.max)) };
  }, [policy, store, current]);
  if (engines.isPending) return <ResourceState kind="loading" rows={2} />;
  if (engines.error)
    return (
      <ResourceState
        kind={classifyError(engines.error)}
        detail={errorDetail(engines.error)}
        error={engines.error}
      />
    );
  return (
    <div className="max-w-3xl space-y-3">
      <ResourceForm
        key={`${store.updated ?? ''}-${current}`}
        mode="edit"
        original={store}
        schema={scaleSchema(t, bounds)}
        fields={replicationFields(t, bounds, bounds.max)}
        initialValues={scaleValues(store)}
        toPayload={(values) => toScalePayload(store, values)}
        onPatch={onPatch}
        submitLabel={t('datastores.scale.submit')}
        mapServerError={(error: ApiError) => {
          const field = serverField(error, 'replicas');
          return field === 'replicas' || field === 'copies'
            ? { fields: { [field]: t('datastores.form.errors.server') }, message: serverDetail(error) }
            : {};
        }}
        testId="datastore-scale"
      />
      {policy?.capability?.scale_down !== true && (
        <p
          className="flex items-start gap-2 text-2xs text-muted-foreground"
          data-testid="datastore-scale-down-note"
        >
          <InfoIcon className="mt-0.5 size-3.5 shrink-0" aria-hidden />
          {t('datastores.scale.noScaleDown')}
        </p>
      )}
      <p className="text-2xs text-muted-foreground">{t('datastores.scale.quota')}</p>
    </div>
  );
}

function LogsTab({ tenantId, datastoreId }: { tenantId: string; datastoreId: string }) {
  const { t, i18n } = useTranslation();
  const logs = useQuery(datastoreLogsQuery(tenantId, datastoreId));
  const lines: LogLine[] = useMemo(() => {
    const time = new Intl.DateTimeFormat(i18n.language, {
      hour: '2-digit',
      minute: '2-digit',
      second: '2-digit',
      hour12: false,
    });
    return (logs.data?.entries ?? []).map((entry) => ({
      ts: entry.at ? time.format(new Date(entry.at)) : '',
      text: entry.source ? `[${entry.source}] ${entry.message ?? ''}` : (entry.message ?? ''),
    }));
  }, [logs.data, i18n.language]);

  if (logs.isPending) return <ResourceState kind="loading" rows={4} />;
  if (logs.error)
    return (
      <ResourceState kind={classifyError(logs.error)} detail={errorDetail(logs.error)} error={logs.error} />
    );
  if (lines.length === 0) return <ResourceState kind="empty" description={t('datastores.logs.empty')} />;
  return (
    <div className="flex h-[28rem] min-h-0 flex-col" data-testid="datastore-logs">
      <LogViewer lines={lines} defaultFollow={false} className="min-h-0 flex-1" />
    </div>
  );
}

function InspectTab({ tenantId, datastoreId }: { tenantId: string; datastoreId: string }) {
  const { t } = useTranslation();
  const inspection = useQuery(datastoreInspectQuery(tenantId, datastoreId));
  const data = inspection.data;
  const columns: ListColumn<ContractInspectedObject>[] = [
    {
      id: 'name',
      header: t('datastores.inspect.columns.name'),
      sortValue: (item) => item.name ?? '',
      cell: (item) => <span className="font-mono text-xs">{item.name ?? '—'}</span>,
    },
    {
      id: 'kind',
      header: t('datastores.inspect.columns.kind'),
      sortValue: (item) => item.kind ?? '',
      cell: (item) => (
        <span className="text-muted-foreground">
          {t(`datastores.inspect.kinds.${item.kind ?? 'other'}`, { defaultValue: item.kind ?? '—' })}
        </span>
      ),
    },
    {
      id: 'properties',
      header: t('datastores.inspect.columns.properties'),
      cell: (item) => (
        <span className="font-mono text-2xs break-all text-muted-foreground">
          {Object.entries(item.properties ?? {})
            .map(
              ([key, value]) => `${key}=${typeof value === 'object' ? JSON.stringify(value) : String(value)}`,
            )
            .join(' · ') || '—'}
        </span>
      ),
    },
  ];
  return (
    <ResourceListPage<ContractInspectedObject>
      title={t('datastores.inspect.title')}
      description={
        data
          ? t(data.truncated ? 'datastores.inspect.summaryTruncated' : 'datastores.inspect.summary', {
              count: data.objects?.length ?? 0,
              elapsed: data.elapsed_ms ?? 0,
            })
          : t('datastores.inspect.description')
      }
      state={{ isPending: inspection.isPending, error: inspection.error, data: asPage(data?.objects) }}
      columns={columns}
      rowKey={(item) => `${item.kind ?? ''}:${item.name ?? ''}`}
      search={{ placeholder: t('datastores.inspect.searchPlaceholder'), text: (item) => item.name ?? '' }}
      defaultSort={{ columnId: 'name', direction: 'asc' }}
      pagination={{ mode: 'client', size: 25 }}
      empty={{
        title: t('datastores.inspect.empty.title'),
        description: t('datastores.inspect.empty.description'),
      }}
      testId="datastore-inspect"
    />
  );
}
