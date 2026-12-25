// SPDX-License-Identifier: Apache-2.0
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import { useNavigate } from '@tanstack/react-router';
import type { TFunction } from 'i18next';
import { KeyRoundIcon, PlusIcon, Trash2Icon } from 'lucide-react';
import { useState } from 'react';
import { useTranslation } from 'react-i18next';
import { toast } from 'sonner';
import { z } from 'zod';
import { projectQuery } from '@/api/queries';
import {
  asPage,
  Can,
  PageHeader,
  ResourceDetailPage,
  ResourceForm,
  ResourceListPage,
  ResourceState,
  type DetailTab,
  type FieldOption,
  type FieldSpec,
  type FormValues,
  type ListColumn,
} from '@/components/patterns';
import { Badge } from '@/components/ui/badge';
import { Button } from '@/components/ui/button';
import { ToggleGroup, ToggleGroupItem } from '@/components/ui/toggle-group';
import { secretsQuery } from '@/features/access/access-api';
import { infrastructuresFullQuery } from '@/features/admin/infrastructures/infrastructure-api';
import { dynamicT, k2Failure, k2Reason } from '@/features/admin/kerberos/k2-errors';
import { realmsQuery, type KerberosRealm } from '@/features/admin/kerberos/realm-api';
import { managedRealmOf } from '@/features/admin/kerberos/realm-model';
import { K2Unavailable } from '@/features/admin/kerberos/realms-tab';
import { connectionsQuery } from '@/features/data/connections/connection-api';
import { DefinitionList, DefinitionRow } from '@/features/data/definition';
import { EntityRef } from '@/features/references/entity-ref';
import { ConfirmDialog } from '@/features/security/confirm-dialog';
import { formatRelative } from '@/lib/format';
import {
  createIdentity,
  deleteIdentity,
  identitiesQuery,
  identityKeys,
  identityQuery,
  IDENTITY_CONTENTS,
  IDENTITY_SOURCES,
  isIdentitySource,
  isTokenIdentity,
  patchIdentity,
  type IdentitySource,
  type KerberosIdentity,
  type KerberosIdentityInput,
} from './identity-api';
import { ClusterSecretGuide } from './identity-guide';
import { identityGuard, identityHref, isIdentityTab, type IdentityTab } from './identity-href';
import {
  clusterSecretCatalog,
  declaredRealms,
  declaresKvno,
  expiryState,
  identityIssues,
  identityValues,
  labelledSecrets,
  managedPrincipal,
  realmOfPrincipal,
  secretLabelOf,
  sourceKey,
  toIdentityEdit,
  toIdentityInput,
  type ClusterSecretRefusal,
  type ExpiryState,
} from './identity-model';
import { identityServerError } from './identity-refusals';

const EXPIRY_TONE: Record<ExpiryState, 'destructive' | 'warning' | 'secondary'> = {
  expired: 'destructive',
  soon: 'warning',
  ok: 'secondary',
  none: 'secondary',
};

const formatDate = (value: string, locale: string) =>
  new Intl.DateTimeFormat(locale, { dateStyle: 'medium', timeZone: 'UTC' }).format(new Date(value));

/** The DECLARED expiry date and its state: "Expired", "Expires soon" (< 14 d), otherwise the date alone. */
export function IdentityExpiry({ identity, now }: { identity: KerberosIdentity; now: Date }) {
  const { t, i18n } = useTranslation();
  const state = expiryState(identity.expires_at, now);
  if (state === 'none' || !identity.expires_at)
    return <span className="text-muted-foreground">{t('kerberosK2.identities.expiry.none')}</span>;
  return (
    <span className="inline-flex flex-wrap items-center gap-2" data-expiry={state}>
      <span className="font-mono text-2xs text-muted-foreground">
        {formatDate(identity.expires_at, i18n.language)}
      </span>
      {(state === 'expired' || state === 'soon') && (
        <Badge variant={EXPIRY_TONE[state]}>{t(`kerberosK2.identities.expiry.${state}`)}</Badge>
      )}
    </span>
  );
}

export function SourceBadge({ source }: { source: IdentitySource | undefined }) {
  const { t } = useTranslation();
  return (
    <Badge variant={source === 'managed' ? 'info' : 'secondary'} data-source={source ?? ''}>
      {t(`kerberosK2.identities.sources.${sourceKey(source)}`)}
    </Badge>
  );
}

/**
 * The name of an identity's realm: the one pointed to, that of the managed KDC, or failing that the end of the
 * principal.
 */
function realmName(identity: KerberosIdentity, realms: readonly KerberosRealm[] | undefined): string {
  if (identity.source === 'managed')
    return managedRealmOf(realms)?.name ?? realmOfPrincipal(identity.principal);
  return (
    realms?.find((realm) => realm.id === identity.realm_id)?.name ?? realmOfPrincipal(identity.principal)
  );
}

/**
 * Kerberos identities of a project (ADR 0114, lot K2): list. `GET …/kerberos-identities` returns a bare array,
 * pagination in memory. 501 `kerberos.identities` (backend from before K2): an explicit state, not an outage.
 */
export function IdentitiesPage({ tenantId, projectId }: { tenantId: string; projectId: string }) {
  const { t } = useTranslation();
  const identities = useQuery(identitiesQuery(tenantId, projectId));
  // The realms name the "Realm" column: read once the list is served (no second 501 before PR 2).
  const realms = useQuery({ ...realmsQuery(tenantId), enabled: identities.isSuccess });
  const project = useQuery(projectQuery(tenantId, projectId));
  const now = new Date();
  const subtitle = project.data?.name
    ? t('kerberosK2.identities.subtitle', { project: project.data.name })
    : t('kerberosK2.identities.subtitle', { context: 'unnamed' });

  if (identities.error && k2Reason(identities.error))
    return (
      <div className="space-y-4 px-6 py-5">
        <PageHeader title={t('kerberosK2.identities.title')} description={subtitle} />
        <K2Unavailable error={identities.error} testId="identities-unavailable" />
      </div>
    );

  const columns: ListColumn<KerberosIdentity>[] = [
    {
      id: 'name',
      header: t('kerberosK2.identities.columns.name'),
      sortValue: (identity) => identity.name ?? '',
      cell: (identity) => (
        <span className="inline-flex items-center gap-2">
          <KeyRoundIcon className="size-3.5 shrink-0 text-muted-foreground" aria-hidden />
          <span className="font-mono text-xs text-foreground">{identity.name ?? identity.id}</span>
        </span>
      ),
    },
    {
      id: 'principal',
      header: t('kerberosK2.identities.columns.principal'),
      sortValue: (identity) => identity.principal ?? '',
      cell: (identity) => <span className="font-mono text-2xs">{identity.principal ?? '—'}</span>,
    },
    {
      id: 'realm',
      header: t('kerberosK2.identities.columns.realm'),
      sortValue: (identity) => realmName(identity, realms.data),
      cell: (identity) => (
        <span className="font-mono text-2xs text-muted-foreground">
          {realmName(identity, realms.data) || '—'}
        </span>
      ),
    },
    {
      id: 'source',
      header: t('kerberosK2.identities.columns.source'),
      sortValue: (identity) => identity.source ?? '',
      cell: (identity) => <SourceBadge source={identity.source} />,
    },
    {
      id: 'kvno',
      header: t('kerberosK2.identities.columns.kvno'),
      align: 'end',
      sortValue: (identity) => identity.kvno ?? 0,
      cell: (identity) => <span className="font-mono text-table">{identity.kvno ?? '—'}</span>,
    },
    {
      id: 'expires',
      header: t('kerberosK2.identities.columns.expires'),
      sortValue: (identity) => identity.expires_at ?? '9999',
      cell: (identity) => <IdentityExpiry identity={identity} now={now} />,
    },
  ];

  return (
    <ResourceListPage<KerberosIdentity>
      title={t('kerberosK2.identities.title')}
      description={subtitle}
      state={{ isPending: identities.isPending, error: identities.error, data: asPage(identities.data) }}
      columns={columns}
      rowKey={(identity) => identity.id ?? identity.name ?? ''}
      rowHref={(identity) =>
        identity.id ? identityHref.identity(tenantId, projectId, identity.id) : undefined
      }
      search={{
        placeholder: t('kerberosK2.identities.search'),
        text: (identity) => `${identity.name ?? ''} ${identity.principal ?? ''}`,
      }}
      filters={[
        {
          id: 'source',
          label: t('kerberosK2.identities.columns.source'),
          options: IDENTITY_SOURCES.map((source) => ({
            value: source,
            label: t(`kerberosK2.identities.sources.${sourceKey(source)}`),
          })),
          match: (identity, value) => identity.source === value,
        },
      ]}
      defaultSort={{ columnId: 'name', direction: 'asc' }}
      pagination={{ mode: 'client', size: 25 }}
      primaryAction={{
        label: t('kerberosK2.identities.new'),
        icon: PlusIcon,
        to: identityHref.newIdentity(tenantId, projectId),
        ...identityGuard(projectId),
      }}
      empty={{
        title: t('kerberosK2.identities.empty.title'),
        description: t('kerberosK2.identities.empty.description'),
      }}
      testId="kerberos-identities-list"
    />
  );
}

type Catalogs = {
  realms: KerberosRealm[];
  realmOptions: FieldOption[];
  managedRealm: string | undefined;
  keytabSecrets: FieldOption[];
  passwordSecrets: FieldOption[];
  /** `cluster-secret`: Kubernetes, private, own namespace (trusted or not); the others, named with their reason. */
  infrastructures: FieldOption[];
  refusedInfrastructures: { name: string; reason: ClusterSecretRefusal }[];
};

/** Realms, tagged secrets and infrastructures: the form's choices. A rejected realm (403, 501) prevents nothing. */
function useIdentityCatalogs(tenantId: string, projectId: string) {
  const { t } = useTranslation();
  const realms = useQuery(realmsQuery(tenantId));
  const secrets = useQuery(secretsQuery(tenantId));
  const infrastructures = useQuery(infrastructuresFullQuery(tenantId));
  const cluster = clusterSecretCatalog(infrastructures.data);
  const catalogs: Catalogs = {
    realms: realms.data ?? [],
    realmOptions: declaredRealms(realms.data),
    managedRealm: managedRealmOf(realms.data)?.name,
    keytabSecrets: labelledSecrets(secrets.data ?? [], projectId, secretLabelOf('keytab')),
    passwordSecrets: labelledSecrets(secrets.data ?? [], projectId, secretLabelOf('password')),
    infrastructures: cluster.selectable.map((infrastructure) => ({
      value: infrastructure.id,
      // The namespace is part of the target, which not everybody is shown.
      label: t(
        !infrastructure.namespace
          ? infrastructure.trusted
            ? 'kerberosK2.identities.form.infrastructureOptionNamed'
            : 'kerberosK2.identities.form.infrastructureOptionNamedUntrusted'
          : infrastructure.trusted
            ? 'kerberosK2.identities.form.infrastructureOption'
            : 'kerberosK2.identities.form.infrastructureOptionUntrusted',
        { name: infrastructure.name, namespace: infrastructure.namespace },
      ),
    })),
    refusedInfrastructures: cluster.refused,
  };
  return {
    catalogs,
    isPending: realms.isPending || secrets.isPending || infrastructures.isPending,
    error: secrets.error ?? infrastructures.error,
  };
}

const secretsFor = (catalogs: Catalogs, source: IdentitySource) =>
  source === 'password' ? catalogs.passwordSecrets : catalogs.keytabSecrets;

function identityFields(t: TFunction, source: IdentitySource, catalogs: Catalogs): FieldSpec[] {
  const form = (key: string, params?: Record<string, string>) =>
    dynamicT(t)(`kerberosK2.identities.form.${key}`, params);
  const fields: FieldSpec[] = [
    {
      name: 'name',
      kind: 'text',
      label: form('name'),
      description: form('nameHelp'),
      required: true,
      placeholder: source === 'managed' ? 'run-project' : 'svc-graal',
    },
  ];
  if (source === 'managed') return fields;
  const secrets = secretsFor(catalogs, source);
  const secretLabel = secretLabelOf(source);
  fields.push(
    {
      name: 'realm',
      kind: 'select',
      label: form('realm'),
      description: catalogs.realmOptions.length > 0 ? form('realmHelp') : form('noRealm'),
      required: true,
      options: catalogs.realmOptions,
    },
    {
      name: 'principal',
      kind: 'text',
      label: form('principal'),
      description: form('principalHelp'),
      required: true,
      placeholder: 'svc-graal@AD.EXAMPLE.COM',
      wide: true,
    },
  );
  if (source === 'keytab' || source === 'password')
    fields.push({
      name: 'secret',
      kind: 'select',
      label: form(source === 'password' ? 'passwordSecret' : 'keytabSecret'),
      description:
        secrets.length > 0
          ? form(source === 'password' ? 'passwordSecretHelp' : 'keytabSecretHelp')
          : form('noSecret', { label: `${secretLabel}=true` }),
      required: true,
      options: secrets,
      wide: true,
    });
  if (source === 'cluster-secret')
    fields.push(
      {
        name: 'infrastructure',
        kind: 'select',
        label: form('infrastructure'),
        description: [
          catalogs.infrastructures.length > 0 ? form('infrastructureHelp') : form('noInfrastructure'),
          catalogs.refusedInfrastructures.length > 0
            ? form('infrastructureRefused', {
                list: catalogs.refusedInfrastructures
                  .map((refused) =>
                    form('infrastructureRefusedItem', {
                      name: refused.name,
                      reason: form(`infrastructureRefusals.${refused.reason}`),
                    }),
                  )
                  .join(', '),
              })
            : '',
        ]
          .filter(Boolean)
          .join(' '),
        required: true,
        options: catalogs.infrastructures,
        wide: true,
      },
      {
        name: 'content',
        kind: 'select',
        label: form('content'),
        options: IDENTITY_CONTENTS.map((content) => ({ value: content, label: form(`contents.${content}`) })),
      },
      {
        name: 'secretName',
        kind: 'text',
        label: form('secretName'),
        description: form('secretNameHelp'),
        required: true,
        placeholder: 'svc-graal-keytab',
      },
      {
        name: 'secretKey',
        kind: 'text',
        label: form('secretKey'),
        description: form('secretKeyHelp'),
        required: true,
        placeholder: 'keytab',
      },
      {
        name: 'kvno',
        kind: 'number',
        label: form('kvno'),
        description: form('kvnoHelp'),
        min: 1,
        // Delegation tokens have no kvno: the field only exists for a keytab.
        visibleWhen: declaresKvno,
      },
    );
  fields.push({
    name: 'expiresAt',
    kind: 'text',
    label: form('expiresAt'),
    description: form('expiresAtHelp'),
    placeholder: '2027-06-30',
  });
  return fields;
}

function identitySchema(t: TFunction, source: IdentitySource, catalogs: Catalogs, currentName?: string) {
  return z.record(z.string(), z.unknown()).superRefine((values, context) => {
    for (const issue of identityIssues(source, values as FormValues, {
      realms: catalogs.realms,
      secrets: secretsFor(catalogs, source),
      managedRealm: catalogs.managedRealm,
      currentName,
      infrastructures: catalogs.infrastructures,
    }))
      context.addIssue({
        code: 'custom',
        path: [issue.path],
        message:
          issue.key === 'required'
            ? 'required'
            : issue.key === 'noKdc'
              ? t('kerberosK2.identities.form.managedNoKdc')
              : dynamicT(t)(`kerberosK2.identities.form.problems.${issue.key}`, issue.params),
      });
  });
}

/** Creation by SOURCE: a choice, then only the fields of that source (the form restarts on each choice). */
export function IdentityCreatePage({
  tenantId,
  projectId,
  source,
  onSourceChange,
}: {
  tenantId: string;
  projectId: string;
  source: IdentitySource;
  onSourceChange: (source: IdentitySource) => void;
}) {
  const { t } = useTranslation();
  const navigate = useNavigate();
  const queryClient = useQueryClient();
  const { catalogs, isPending, error } = useIdentityCatalogs(tenantId, projectId);
  const back = () => void navigate({ to: identityHref.identities(tenantId, projectId) });
  return (
    <div className="mx-auto max-w-3xl space-y-6 px-6 py-5" data-testid="identity-create">
      <PageHeader
        title={t('kerberosK2.identities.newTitle')}
        description={t('kerberosK2.identities.newSubtitle')}
      />
      <section className="space-y-2">
        <h2 className="text-caption text-muted-foreground uppercase">
          {t('kerberosK2.identities.sourceLabel')}
        </h2>
        <ToggleGroup
          type="single"
          variant="outline"
          spacing={2}
          value={source}
          onValueChange={(next) => (isIdentitySource(next) ? onSourceChange(next) : undefined)}
          className="grid w-full grid-cols-1 items-stretch gap-2 sm:grid-cols-2"
          aria-label={t('kerberosK2.identities.sourceLabel')}
        >
          {IDENTITY_SOURCES.map((choice) => (
            <ToggleGroupItem
              key={choice}
              value={choice}
              data-testid={`identity-source-${choice}`}
              className="h-full w-full flex-col items-start justify-start gap-1 rounded-lg px-3 py-2.5 text-left whitespace-normal data-[state=on]:border-signal-text data-[state=on]:bg-surface-2"
            >
              <span className="text-body font-medium text-foreground">
                {t(`kerberosK2.identities.sources.${sourceKey(choice)}`)}
              </span>
              <span className="text-2xs text-muted-foreground">
                {t(`kerberosK2.identities.sourceHelp.${sourceKey(choice)}`)}
              </span>
            </ToggleGroupItem>
          ))}
        </ToggleGroup>
      </section>
      {source === 'managed' && (
        <p
          className="rounded-lg border bg-surface-1 px-3 py-2 text-control text-foreground"
          data-testid="identity-managed-principal"
        >
          {catalogs.managedRealm ? (
            <span className="font-mono">
              {t('kerberosK2.identities.form.managedPrincipal', {
                principal: managedPrincipal(projectId, catalogs.managedRealm),
              })}
            </span>
          ) : (
            <span className="text-muted-foreground">{t('kerberosK2.identities.form.managedNoKdc')}</span>
          )}
        </p>
      )}
      {source === 'cluster-secret' && <ClusterSecretGuide />}
      {isPending ? (
        <ResourceState kind="loading" rows={4} />
      ) : error ? (
        <ResourceState kind="error" error={error} />
      ) : (
        <ResourceForm
          key={source}
          mode="create"
          schema={identitySchema(t, source, catalogs)}
          fields={identityFields(t, source, catalogs)}
          initialValues={identityValues()}
          toPayload={(values) => toIdentityInput(source, values)}
          onCreate={async (payload) => {
            const created = await createIdentity(projectId, payload as KerberosIdentityInput);
            toast.success(t('kerberosK2.identities.form.created', { name: created.name ?? '' }));
            await queryClient.invalidateQueries({ queryKey: identityKeys.all(tenantId, projectId) });
            await navigate({
              to: created.id
                ? identityHref.identity(tenantId, projectId, created.id)
                : identityHref.identities(tenantId, projectId),
            });
          }}
          onCancel={back}
          mapServerError={identityServerError(t)}
          submitLabel={t('kerberosK2.identities.form.submit')}
          permission={identityGuard(projectId)}
          testId="identity-form"
        />
      )}
    </div>
  );
}

function SummaryTab({
  tenantId,
  projectId,
  identity,
}: {
  tenantId: string;
  projectId: string;
  identity: KerberosIdentity;
}) {
  const { t, i18n } = useTranslation();
  const realms = useQuery(realmsQuery(tenantId));
  const connections = useQuery(connectionsQuery(tenantId, projectId));
  const usedBy = (connections.data ?? []).filter(
    (connection) => connection.kerberos_identity_id === identity.id,
  );
  const mono = (value: string | number | undefined) => (
    <span className="font-mono text-xs">{value === undefined || value === '' ? '—' : value}</span>
  );
  const now = new Date();
  const declared = (testId: string) => (
    <span className="text-2xs text-muted-foreground" data-testid={testId}>
      {t('kerberosK2.identities.detail.declared')}
    </span>
  );
  return (
    <div className="max-w-3xl space-y-4">
      <DefinitionList testId="identity-summary">
        <DefinitionRow label={t('kerberosK2.identities.columns.principal')}>
          <span className="inline-flex flex-wrap items-center gap-2">
            {mono(identity.principal)}
            {isTokenIdentity(identity) && declared('identity-principal-declared')}
          </span>
        </DefinitionRow>
        <DefinitionRow label={t('kerberosK2.identities.columns.realm')}>
          {identity.source === 'managed' ? (
            <span className="inline-flex items-center gap-2">
              {mono(realmName(identity, realms.data))}
              <Badge variant="info">{t('kerberosK2.identities.managedRealm')}</Badge>
            </span>
          ) : (
            <EntityRef tenantId={tenantId} kind="kerberosRealm" id={identity.realm_id} />
          )}
        </DefinitionRow>
        <DefinitionRow label={t('kerberosK2.identities.columns.source')}>
          <SourceBadge source={identity.source} />
        </DefinitionRow>
        {identity.secret_id && (
          <DefinitionRow label={t('kerberosK2.identities.detail.secret')}>
            <EntityRef tenantId={tenantId} kind="secret" id={identity.secret_id} />
          </DefinitionRow>
        )}
        {identity.source === 'cluster-secret' && (
          <>
            <DefinitionRow label={t('kerberosK2.identities.detail.infrastructure')}>
              <EntityRef tenantId={tenantId} kind="infrastructure" id={identity.infrastructure_id} />
            </DefinitionRow>
            <DefinitionRow label={t('kerberosK2.identities.detail.secretName')}>
              {mono(
                identity.secret_name ? `${identity.secret_name} / ${identity.secret_key ?? ''}` : undefined,
              )}
            </DefinitionRow>
            <DefinitionRow label={t('kerberosK2.identities.detail.content')}>
              {t(`kerberosK2.identities.form.contents.${identity.content ?? 'keytab'}`)}
            </DefinitionRow>
          </>
        )}
        <DefinitionRow label={t('kerberosK2.identities.columns.kvno')}>
          <span className="inline-flex items-center gap-2">
            {mono(identity.kvno)}
            {identity.source === 'cluster-secret' &&
              identity.kvno !== undefined &&
              declared('identity-kvno-declared')}
            {identity.kvno_observed_at && (
              <span className="text-2xs text-muted-foreground">
                {t('kerberosK2.identities.detail.kvnoObservedAt')}{' '}
                {formatRelative(new Date(identity.kvno_observed_at), now, i18n.language)}
              </span>
            )}
          </span>
        </DefinitionRow>
        {identity.enctypes_observed?.length ? (
          <DefinitionRow label={t('kerberosK2.identities.detail.enctypesObserved')}>
            <span className="flex flex-col font-mono text-2xs">
              {identity.enctypes_observed.map((enctype) => (
                <span key={enctype}>{enctype}</span>
              ))}
            </span>
          </DefinitionRow>
        ) : null}
        <DefinitionRow label={t('kerberosK2.identities.columns.expires')}>
          <IdentityExpiry identity={identity} now={now} />
        </DefinitionRow>
        <DefinitionRow label={t('kerberosK2.identities.detail.usedBy')}>
          {usedBy.length === 0 ? (
            <span className="text-muted-foreground">{t('kerberosK2.identities.detail.noConnection')}</span>
          ) : (
            <span className="flex flex-col gap-1" data-testid="identity-used-by">
              {usedBy.map((connection) => (
                <EntityRef
                  key={connection.id}
                  tenantId={tenantId}
                  kind="connection"
                  id={connection.id}
                  scope={{ projectId }}
                />
              ))}
            </span>
          )}
        </DefinitionRow>
        <DefinitionRow label={t('kerberosK2.identities.detail.owner')}>
          <EntityRef tenantId={tenantId} kind="principal" id={identity.owner} />
        </DefinitionRow>
        <DefinitionRow label={t('kerberosK2.identities.detail.updated')}>
          <span className="text-muted-foreground">
            {identity.updated ? formatRelative(new Date(identity.updated), now, i18n.language) : '—'}
          </span>
        </DefinitionRow>
      </DefinitionList>
    </div>
  );
}

function DefinitionTab({
  tenantId,
  projectId,
  identity,
}: {
  tenantId: string;
  projectId: string;
  identity: KerberosIdentity;
}) {
  const { t } = useTranslation();
  const queryClient = useQueryClient();
  const { catalogs, isPending, error } = useIdentityCatalogs(tenantId, projectId);
  const source = identity.source ?? 'keytab';
  if (isPending) return <ResourceState kind="loading" rows={4} />;
  if (error) return <ResourceState kind="error" error={error} />;
  return (
    <div className="max-w-3xl">
      <ResourceForm
        mode="edit"
        original={identity}
        schema={identitySchema(t, source, catalogs, identity.name)}
        fields={identityFields(t, source, catalogs)}
        initialValues={identityValues(identity)}
        toPayload={(values) => toIdentityEdit(identity, values)}
        onPatch={async (operations) => {
          const saved = await patchIdentity(projectId, identity.id ?? '', operations);
          toast.success(t('kerberosK2.identities.detail.saved', { name: saved.name ?? identity.name ?? '' }));
          await queryClient.invalidateQueries({ queryKey: identityKeys.all(tenantId, projectId) });
        }}
        mapServerError={identityServerError(t)}
        permission={identityGuard(projectId)}
        testId="identity-definition"
      />
    </div>
  );
}

function DeleteIdentity({
  tenantId,
  projectId,
  identity,
}: {
  tenantId: string;
  projectId: string;
  identity: KerberosIdentity;
}) {
  const { t } = useTranslation();
  const navigate = useNavigate();
  const queryClient = useQueryClient();
  const [open, setOpen] = useState(false);
  const name = identity.name ?? identity.id ?? '';
  const remove = useMutation({
    mutationFn: () => deleteIdentity(projectId, identity.id ?? ''),
    onSuccess: async () => {
      setOpen(false);
      toast.success(t('kerberosK2.identities.detail.removed', { name }));
      // Leave the page BEFORE invalidating: the list covers the key of the deleted identity (otherwise a 404 in the
      // console).
      await navigate({ to: identityHref.identities(tenantId, projectId), replace: true });
      await queryClient.invalidateQueries({ queryKey: identityKeys.all(tenantId, projectId) });
    },
    // 409 `KERBEROS_IDENTITY_IN_USE`: a connection still points to it — stated plainly, translated.
    onError: (error) => {
      setOpen(false);
      toast.error(k2Failure(t, error));
    },
  });
  return (
    <>
      <Can {...identityGuard(projectId)} mode="disable">
        <Button
          variant="outline"
          className="text-danger-text"
          onClick={() => setOpen(true)}
          data-testid="identity-delete"
        >
          <Trash2Icon />
          {t('kerberosK2.identities.detail.remove')}
        </Button>
      </Can>
      <ConfirmDialog
        open={open}
        onOpenChange={setOpen}
        title={t('kerberosK2.identities.detail.removeTitle', { name })}
        description={t('kerberosK2.identities.detail.removeConfirm')}
        confirmLabel={t('kerberosK2.identities.detail.remove')}
        pending={remove.isPending}
        onConfirm={() => remove.mutate()}
        testId="identity-delete-dialog"
      />
    </>
  );
}

export function IdentityDetailPage({
  tenantId,
  projectId,
  identityId,
  tab,
  onTabChange,
}: {
  tenantId: string;
  projectId: string;
  identityId: string;
  tab: IdentityTab;
  onTabChange: (tab: IdentityTab) => void;
}) {
  const { t } = useTranslation();
  const identity = useQuery(identityQuery(tenantId, projectId, identityId));
  const data = identity.data;
  if (identity.error && k2Reason(identity.error))
    return (
      <div className="px-6 py-5">
        <K2Unavailable error={identity.error} testId="identity-unavailable" />
      </div>
    );
  const tabs: DetailTab[] = data
    ? [
        {
          id: 'summary',
          label: t('kerberosK2.identities.detail.tabs.summary'),
          content: () => <SummaryTab tenantId={tenantId} projectId={projectId} identity={data} />,
        },
        {
          id: 'definition',
          label: t('kerberosK2.identities.detail.tabs.definition'),
          content: () => <DefinitionTab tenantId={tenantId} projectId={projectId} identity={data} />,
        },
      ]
    : [];
  return (
    <ResourceDetailPage
      title={<span className="font-mono">{data?.name ?? identityId}</span>}
      status={<SourceBadge source={data?.source} />}
      description={data?.principal ?? ''}
      backTo={identityHref.identities(tenantId, projectId)}
      backLabel={t('kerberosK2.identities.title')}
      state={{
        isPending: identity.isPending,
        error: identity.error,
        found: !identity.isSuccess || Boolean(data?.id),
      }}
      tabs={tabs}
      activeTab={tab}
      onTabChange={(next) => onTabChange(isIdentityTab(next) ? next : 'summary')}
      actions={
        data ? <DeleteIdentity tenantId={tenantId} projectId={projectId} identity={data} /> : undefined
      }
      testId="identity-detail"
    />
  );
}
