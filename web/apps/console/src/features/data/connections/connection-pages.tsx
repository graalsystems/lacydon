// SPDX-License-Identifier: Apache-2.0
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import { useNavigate } from '@tanstack/react-router';
import { PlugIcon, PlusIcon } from 'lucide-react';
import { useTranslation } from 'react-i18next';
import { toast } from 'sonner';
import { projectQuery } from '@/api/queries';
import {
  asPage,
  classifyError,
  errorDetail,
  PageHeader,
  ResourceDetailPage,
  ResourceForm,
  ResourceListPage,
  ResourceState,
  type DetailTab,
  type ListColumn,
} from '@/components/patterns';
import { Badge } from '@/components/ui/badge';
import { accessKeys, createSecret, secretsQuery } from '@/features/access/access-api';
import { DeleteAction } from '@/features/access/delete-action';
import { bindingVariables, isOAuthAuthType } from '@/features/jobs/connection-bindings';
import { EphemeralMutations } from '@/features/access/ephemeral-mutations';
import { bucketsQuery } from '@/features/data/buckets/bucket-api';
import { formatRelative } from '@/lib/format';
import { WorkloadIcon } from '@/components/ui/tech-icon';
import { DefinitionList, DefinitionRow } from '../definition';
import {
  connectionDestination,
  connectionKeys,
  connectionQuery,
  connectionsQuery,
  createConnection,
  connectionKindsQuery,
  isDatabaseType,
  MODULE_TYPE,
  isKnownConnectionType,
  patchConnection,
  deleteConnection,
  type ContractConnection,
} from './connection-api';
import {
  connectionDefaults,
  connectionFields,
  connectionSchema,
  connectionValues,
  secretChoices,
  toConnectionEditPayload,
  toConnectionPayload,
  type ConnectionCatalogs,
  type ConnectionCreatePayload,
} from './connection-forms';
import { DatabaseKindNotice } from './connection-kinds';
import { connectionHref } from './connection-href';
import { ConnectionExploreTab } from './connection-explore';
import { CONNECTION_TABS, type ConnectionTab } from './connection-tabs';
import { ConnectionUsedBy } from './connection-used-by';
import { ConnectionTestTab } from './connection-test';
import { EntityRef } from '@/features/references/entity-ref';
import { identitiesQuery, isTokenIdentity } from '@/features/data/kerberos-identities/identity-api';
import { ConnectionKerberosRows, KerberosIdentityHint } from './connection-kerberos-convert';
import { isKerberosType } from './connection-kerberos';

/** Read = `/project/read`; write, test, inspect = `/project/edit` (`DataConnectionManager`). */
export const editGuard = (projectId: string) => ({
  permission: '/project/edit',
  resource: { type: 'project', id: projectId },
});

export function ConnectionTypeLabel({ type, kind }: { type: string | undefined; kind?: string | undefined }) {
  const { t } = useTranslation();
  return (
    <span className="inline-flex items-center gap-2 whitespace-nowrap">
      <WorkloadIcon kind="connection" type={type} className="size-3.5 text-muted-foreground" />
      {type === MODULE_TYPE && kind
        ? kind
        : isKnownConnectionType(type)
          ? t(`connections.types.${type}`)
          : (type ?? '—')}
    </span>
  );
}

/**
 * The MANAGED resource the connection points to (ADR 0108): the warehouse, stream or bucket, by name and a link
 * to its page. Nothing for an ordinary connection.
 */
function LinkedResourceRow({ tenantId, connection }: { tenantId: string; connection: ContractConnection }) {
  const { t } = useTranslation();
  const linked = connection.data_warehouse_id
    ? ({ kind: 'warehouse', id: connection.data_warehouse_id } as const)
    : connection.stream_id
      ? ({ kind: 'stream', id: connection.stream_id } as const)
      : connection.type === 's3' && connection.bucket_id
        ? ({ kind: 'bucket', id: connection.bucket_id } as const)
        : undefined;
  if (!linked) return null;
  return (
    <DefinitionRow label={t('connections.detail.resource')}>
      <span className="inline-flex items-center gap-2" data-testid="connection-resource">
        <EntityRef tenantId={tenantId} kind={linked.kind} id={linked.id} />
        {connection.managed && <Badge variant="secondary">{t('connections.detail.managed')}</Badge>}
      </span>
    </DefinitionRow>
  );
}

/** Readable destination: `host:port`, the base URL, or the bucket. */
function destinationOf(connection: ContractConnection): string {
  if (connection.type === 's3') return connection.bucket_id ?? '—';
  if (connection.type === 'http') return connection.base_url ?? '—';
  return connectionDestination(connection) ?? '—';
}

/**
 * Data connections of a project (lot L07): list. `GET /projects/{id}/connections` returns a
 * bare array: pagination in memory.
 */
export function ConnectionsPage({ tenantId, projectId }: { tenantId: string; projectId: string }) {
  const { t, i18n } = useTranslation();
  const connections = useQuery(connectionsQuery(tenantId, projectId));
  const project = useQuery(projectQuery(tenantId, projectId));
  const now = new Date();
  const columns: ListColumn<ContractConnection>[] = [
    {
      id: 'name',
      header: t('connections.columns.name'),
      sortValue: (connection) => connection.name ?? '',
      cell: (connection) => (
        <span className="inline-flex items-center gap-2">
          <PlugIcon className="size-3.5 shrink-0 text-muted-foreground" aria-hidden />
          <span className="font-mono text-xs text-foreground">{connection.name ?? connection.id}</span>
        </span>
      ),
    },
    {
      id: 'type',
      header: t('connections.columns.type'),
      sortValue: (connection) => connection.type ?? '',
      cell: (connection) => <ConnectionTypeLabel type={connection.type} kind={connection.kind} />,
    },
    {
      id: 'destination',
      header: t('connections.columns.destination'),
      cell: (connection) => (
        <span className="font-mono text-2xs text-muted-foreground">{destinationOf(connection)}</span>
      ),
    },
    {
      id: 'secret',
      header: t('connections.columns.secret'),
      cell: (connection) => <EntityRef tenantId={tenantId} kind="secret" id={connection.secret_id} />,
    },
    {
      id: 'updated',
      header: t('connections.columns.updated'),
      align: 'end',
      className: 'whitespace-nowrap',
      sortValue: (connection) => connection.updated ?? '',
      cell: (connection) => (
        <span className="text-muted-foreground">
          {connection.updated ? formatRelative(new Date(connection.updated), now, i18n.language) : '—'}
        </span>
      ),
    },
  ];
  return (
    <ResourceListPage<ContractConnection>
      title={t('connections.title')}
      description={
        project.data?.name
          ? t('connections.subtitle', { project: project.data.name })
          : t('connections.subtitle', { context: 'unnamed' })
      }
      state={{ isPending: connections.isPending, error: connections.error, data: asPage(connections.data) }}
      columns={columns}
      rowKey={(connection) => connection.id ?? connection.name ?? ''}
      rowHref={(connection) =>
        connection.id ? connectionHref.connection(tenantId, projectId, connection.id) : undefined
      }
      search={{
        placeholder: t('connections.searchPlaceholder'),
        text: (connection) =>
          `${connection.name ?? ''} ${connection.description ?? ''} ${connection.host ?? ''} ${connection.base_url ?? ''}`,
      }}
      filters={[
        {
          id: 'type',
          label: t('connections.columns.type'),
          options: [...new Set((connections.data ?? []).map((connection) => connection.type ?? ''))]
            .filter(isKnownConnectionType)
            .map((type) => ({ value: type, label: t(`connections.types.${type}`) })),
          match: (connection, value) => connection.type === value,
        },
      ]}
      defaultSort={{ columnId: 'name', direction: 'asc' }}
      pagination={{ mode: 'client', size: 25 }}
      primaryAction={{
        label: t('connections.new'),
        icon: PlusIcon,
        to: connectionHref.newConnection(tenantId, projectId),
        ...editGuard(projectId),
      }}
      empty={{ title: t('connections.empty.title'), description: t('connections.empty.description') }}
      testId="connections-list"
    />
  );
}

/**
 * Buckets, secrets and Kerberos identities of the project: the form's choices. The identities (ADR 0114, K2) are
 * only read for a kerberized type; if rejected or not yet served (403, 501), they block nothing: only the old mode
 * remains offered.
 */
function useConnectionCatalogs(tenantId: string, projectId: string, withIdentities = true) {
  const { t } = useTranslation();
  const buckets = useQuery(bucketsQuery(tenantId));
  const secrets = useQuery(secretsQuery(tenantId));
  const identities = useQuery({ ...identitiesQuery(tenantId, projectId), enabled: withIdentities });
  // Refused or unreadable: no declared kind is offered, nothing else is blocked.
  const kinds = useQuery(connectionKindsQuery(tenantId));
  const catalogs: ConnectionCatalogs = {
    buckets: (buckets.data ?? [])
      .filter((bucket): bucket is typeof bucket & { id: string } => Boolean(bucket.id))
      .map((bucket) => ({ value: bucket.id, label: bucket.name ?? bucket.id })),
    secrets: secretChoices(secrets.data ?? [], projectId),
    identities: (identities.data ?? [])
      .filter((identity) => identity.id)
      .map((identity) => {
        const label = identity.principal
          ? `${identity.name ?? ''} — ${identity.principal}`
          : (identity.name ?? '');
        return {
          value: identity.id ?? '',
          label: isTokenIdentity(identity) ? t('kerberosK2.connection.identityTokens', { label }) : label,
        };
      }),
    identitiesUnavailable: identities.isError,
    tokenIdentities: (identities.data ?? []).filter(isTokenIdentity).map((identity) => identity.id ?? ''),
    kinds: kinds.data ?? [],
  };
  return {
    catalogs,
    isPending: buckets.isPending || secrets.isPending || kinds.isPending,
    error: buckets.error ?? secrets.error,
  };
}

export function ConnectionCreatePage({ tenantId, projectId }: { tenantId: string; projectId: string }) {
  const { t } = useTranslation();
  const navigate = useNavigate();
  const queryClient = useQueryClient();
  const { catalogs, isPending, error } = useConnectionCatalogs(tenantId, projectId);
  const create = useMutation({
    // The value of a secret created here is in `variables`: the mutation is not kept after use.
    gcTime: 0,
    mutationFn: async ({ connection, secret }: ConnectionCreatePayload) => {
      if (!secret) return { created: await createConnection(projectId, connection) };
      const stored = await createSecret(secret);
      toast.success(
        t('connections.createdWithSecret', {
          secret: stored.name ?? secret.name,
          host: secret.labels['lowcode-host'] ?? '',
        }),
      );
      await queryClient.invalidateQueries({ queryKey: accessKeys.secrets(tenantId) });
      return {
        created: await createConnection(projectId, {
          ...connection,
          ...(stored.id ? { secret_id: stored.id } : {}),
        }),
      };
    },
    onSuccess: async ({ created }) => {
      toast.success(t('connections.created', { name: created.name ?? '' }));
      await queryClient.invalidateQueries({ queryKey: connectionKeys.all(tenantId, projectId) });
      await navigate({
        to: created.id
          ? connectionHref.connection(tenantId, projectId, created.id)
          : connectionHref.connections(tenantId, projectId),
      });
    },
  });
  return (
    <div className="mx-auto max-w-3xl space-y-6 px-6 py-5">
      <PageHeader title={t('connections.newTitle')} description={t('connections.newSubtitle')} />
      {isPending ? (
        <ResourceState kind="loading" rows={4} />
      ) : error ? (
        <ResourceState kind={classifyError(error)} detail={errorDetail(error)} error={error} />
      ) : (
        // The value of a secret created here must not survive in the form's mutation cache.
        <EphemeralMutations>
          <ResourceForm
            mode="create"
            schema={connectionSchema(t, catalogs, 'create')}
            fields={connectionFields(t, catalogs, 'create')}
            initialValues={connectionDefaults()}
            toPayload={(values) => toConnectionPayload(values, projectId, catalogs.kinds)}
            onCreate={(payload) => create.mutateAsync(payload as ConnectionCreatePayload)}
            onCancel={() => void navigate({ to: connectionHref.connections(tenantId, projectId) })}
            permission={editGuard(projectId)}
            testId="connection-form"
          >
            <KerberosIdentityHint tenantId={tenantId} projectId={projectId} />
          </ResourceForm>
        </EphemeralMutations>
      )}
    </div>
  );
}

function SummaryTab({
  tenantId,
  projectId,
  connection,
}: {
  tenantId: string;
  projectId: string;
  connection: ContractConnection;
}) {
  const { t, i18n } = useTranslation();
  const mono = (value: string | number | undefined) => (
    <span className="font-mono text-xs">{value === undefined || value === '' ? '—' : value}</span>
  );
  const db = isDatabaseType(connection.type);
  return (
    <div className="max-w-3xl space-y-4">
      {connection.type === MODULE_TYPE && (
        <DatabaseKindNotice tenantId={tenantId} kind={connection.kind ?? ''} />
      )}
      <DefinitionList testId="connection-summary">
        <DefinitionRow label={t('connections.columns.type')}>
          <ConnectionTypeLabel type={connection.type} kind={connection.kind} />
        </DefinitionRow>
        <DefinitionRow label={t('connections.detail.destination')}>
          {mono(destinationOf(connection))}
        </DefinitionRow>
        <LinkedResourceRow tenantId={tenantId} connection={connection} />
        <ConnectionKerberosRows tenantId={tenantId} projectId={projectId} connection={connection} />
        {db && (
          <>
            <DefinitionRow label={t('connections.fields.database')}>
              {mono(connection.database)}
            </DefinitionRow>
            <DefinitionRow label={t('connections.fields.schema')}>{mono(connection.schema)}</DefinitionRow>
            <DefinitionRow label={t('connections.fields.sslMode')}>
              {/* ADR 0108: towards a MANAGED warehouse, graal-api pins ITS certificate, whatever ssl_mode is. */}
              {connection.data_warehouse_id ? (
                <span data-testid="connection-tls-pinned">{t('connections.sslModes.pinned')}</span>
              ) : (
                t(`connections.sslModes.${connection.ssl_mode ?? 'default'}`)
              )}
            </DefinitionRow>
          </>
        )}
        {connection.username !== undefined && (
          <DefinitionRow label={t('connections.fields.username')}>{mono(connection.username)}</DefinitionRow>
        )}
        {connection.type === 'http' && (
          <DefinitionRow label={t('connections.fields.authType')}>
            {t(`connections.authTypes.${connection.auth_type ?? 'none'}`)}
            {connection.auth_header ? ` · ${connection.auth_header}` : ''}
          </DefinitionRow>
        )}
        {connection.type === 'http' && isOAuthAuthType(connection.auth_type) && (
          <>
            <DefinitionRow label={t('connections.fields.tokenUrl')}>
              {mono(connection.token_url)}
            </DefinitionRow>
            <DefinitionRow label={t('connections.fields.clientId')}>
              {mono(connection.client_id)}
            </DefinitionRow>
            {connection.scope && (
              <DefinitionRow label={t('connections.fields.scope')}>{mono(connection.scope)}</DefinitionRow>
            )}
            {connection.token_subject && (
              <DefinitionRow label={t('connections.fields.tokenSubject')}>
                {mono(connection.token_subject)}
              </DefinitionRow>
            )}
            <DefinitionRow label={t('connections.detail.runVariables')}>
              <span className="flex flex-col gap-0.5" data-testid="connection-run-variables">
                {bindingVariables('http', '<PREFIX>', connection.auth_type).map((variable) => (
                  <span key={variable.name} className="font-mono text-xs">
                    {variable.name}
                    {variable.kind !== 'plain' && (
                      <span className="font-without text-muted-foreground">
                        {' · '}
                        {t(`connectionBindings.summary.${variable.kind}`)}
                      </span>
                    )}
                  </span>
                ))}
              </span>
            </DefinitionRow>
          </>
        )}
        {connection.type === 'hdfs' && (
          <DefinitionRow label={t('connections.fields.rpcPort')}>
            {mono(connection.rpc_port ?? 8020)}
          </DefinitionRow>
        )}
        {connection.type === 'hive-metastore' && (
          <DefinitionRow label={t('connections.fields.hiveVersion')}>
            <span data-testid="connection-hive-version">
              {t(
                connection.hive_version
                  ? `connections.hiveVersions.v${connection.hive_version}`
                  : 'connections.hiveVersions.default',
              )}
            </span>
          </DefinitionRow>
        )}
        {!db && <DefinitionRow label={t('connections.fields.path')}>{mono(connection.path)}</DefinitionRow>}
        {connection.type === 'sftp' && (
          <DefinitionRow label={t('connections.fields.hostKey')}>
            {connection.host_key ? (
              <span className="font-mono text-2xs" data-testid="connection-host-key">
                {connection.host_key}
              </span>
            ) : (
              <Badge variant="warning">{t('connections.detail.hostKeyMissing')}</Badge>
            )}
          </DefinitionRow>
        )}
        <DefinitionRow label={t('connections.columns.secret')}>
          <EntityRef
            tenantId={tenantId}
            kind="secret"
            id={connection.secret_id}
            empty={t('connections.detail.noSecret')}
          />
        </DefinitionRow>
        <DefinitionRow label={t('connections.columns.owner')}>
          <EntityRef tenantId={tenantId} kind="principal" id={connection.owner} />
        </DefinitionRow>
        <DefinitionRow label={t('connections.columns.updated')}>
          <span className="text-muted-foreground">
            {connection.updated
              ? formatRelative(new Date(connection.updated), new Date(), i18n.language)
              : '—'}
          </span>
        </DefinitionRow>
      </DefinitionList>
      <p className="text-control text-muted-foreground">{connection.description || '—'}</p>
      {/* ADR 0109: the project's jobs that bind this connection (one query: the job list). */}
      {connection.id && (
        <ConnectionUsedBy tenantId={tenantId} projectId={projectId} connectionId={connection.id} />
      )}
    </div>
  );
}

function DefinitionTab({
  tenantId,
  projectId,
  connection,
}: {
  tenantId: string;
  projectId: string;
  connection: ContractConnection;
}) {
  const { t } = useTranslation();
  const queryClient = useQueryClient();
  const kerberos = isKerberosType(connection.type);
  const { catalogs, isPending, error } = useConnectionCatalogs(tenantId, projectId, kerberos);
  // ADR 0108: the platform's connection follows its resource; its server fields cannot be modified from here.
  if (connection.managed)
    return (
      <p className="max-w-3xl text-control text-muted-foreground" data-testid="connection-managed-note">
        {t('connections.detail.managedNote')}
      </p>
    );
  if (isPending) return <ResourceState kind="loading" rows={4} />;
  if (error) return <ResourceState kind={classifyError(error)} detail={errorDetail(error)} error={error} />;
  return (
    <div className="max-w-3xl">
      <ResourceForm
        mode="edit"
        original={connection}
        schema={connectionSchema(t, catalogs, 'edit', connection.name)}
        fields={connectionFields(t, catalogs, 'edit')}
        initialValues={connectionValues(connection)}
        toPayload={(values) => toConnectionEditPayload(connection, values)}
        onPatch={async (operations) => {
          await patchConnection(projectId, connection.id ?? '', operations);
          toast.success(t('connections.saved'));
          await queryClient.invalidateQueries({ queryKey: connectionKeys.all(tenantId, projectId) });
          await queryClient.invalidateQueries({
            queryKey: connectionKeys.connection(tenantId, projectId, connection.id ?? ''),
          });
        }}
        permission={editGuard(projectId)}
        testId="connection-definition"
      >
        {kerberos && <KerberosIdentityHint tenantId={tenantId} projectId={projectId} />}
      </ResourceForm>
    </div>
  );
}

export function ConnectionDetailPage({
  tenantId,
  projectId,
  connectionId,
  tab,
  object,
  onTabChange,
}: {
  tenantId: string;
  projectId: string;
  connectionId: string;
  tab: ConnectionTab;
  object: string;
  onTabChange: (tab: ConnectionTab) => void;
}) {
  const { t } = useTranslation();
  const connection = useQuery(connectionQuery(tenantId, projectId, connectionId));
  const data = connection.data;
  const name = data?.name ?? connectionId;
  const tabs: DetailTab[] = data
    ? [
        {
          id: 'summary',
          label: t('connections.detail.tabs.summary'),
          content: () => <SummaryTab tenantId={tenantId} projectId={projectId} connection={data} />,
        },
        {
          id: 'test',
          label: t('connections.detail.tabs.test'),
          content: () => <ConnectionTestTab tenantId={tenantId} projectId={projectId} connection={data} />,
        },
        {
          id: 'explore',
          label: t('connections.detail.tabs.explore'),
          ...editGuard(projectId),
          content: () => (
            <ConnectionExploreTab
              tenantId={tenantId}
              projectId={projectId}
              connection={data}
              object={object}
            />
          ),
        },
        {
          id: 'definition',
          label: t('connections.detail.tabs.definition'),
          content: () => <DefinitionTab tenantId={tenantId} projectId={projectId} connection={data} />,
        },
      ]
    : [];
  return (
    <ResourceDetailPage
      title={<span className="font-mono">{name}</span>}
      status={
        <Badge variant="secondary">
          <ConnectionTypeLabel type={data?.type} kind={data?.kind} />
        </Badge>
      }
      description={data?.description ?? ''}
      backTo={connectionHref.connections(tenantId, projectId)}
      backLabel={t('connections.title')}
      state={{
        isPending: connection.isPending,
        error: connection.error,
        found: !connection.isSuccess || Boolean(data?.id),
      }}
      tabs={tabs}
      activeTab={tab}
      onTabChange={(next) => onTabChange(CONNECTION_TABS.parse(next))}
      actions={
        // ADR 0108: the platform's connection goes away with its resource (the server rejects otherwise, 400).
        data?.managed ? undefined : (
          <DeleteAction
            label={t('connections.detail.delete')}
            confirm={t('connections.detail.confirmDelete', { name })}
            deleted={t('connections.detail.deleted', { name })}
            {...editGuard(projectId)}
            remove={() => deleteConnection(projectId, connectionId)}
            invalidate={[connectionKeys.all(tenantId, projectId)]}
            backTo={connectionHref.connections(tenantId, projectId)}
            testId="connection-delete"
          />
        )
      }
      testId="connection-detail"
    />
  );
}
