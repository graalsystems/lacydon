// SPDX-License-Identifier: Apache-2.0
import type { ApiError } from '@graal/api';
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import { Link } from '@tanstack/react-router';
import type { TFunction } from 'i18next';
import {
  DownloadIcon,
  KeyRoundIcon,
  RotateCwIcon,
  TicketIcon,
  Trash2Icon,
  UserCheckIcon,
  UserXIcon,
} from 'lucide-react';
import { useState, type ReactNode } from 'react';
import { useTranslation } from 'react-i18next';
import { toast } from 'sonner';
import { z } from 'zod';
import {
  Can,
  classifyError,
  errorDetail,
  ResourceDetailPage,
  ResourceForm,
  ResourceListPage,
  ResourceState,
  type DetailTab,
  type FieldSpec,
  type ListColumn,
} from '@/components/patterns';
import { Badge } from '@/components/ui/badge';
import { Button } from '@/components/ui/button';
import { Label } from '@/components/ui/label';
import { Spinner } from '@/components/ui/spinner';
import { Switch } from '@/components/ui/switch';
import { membersQuery, type ContractMember } from '@/features/access/access-api';
import { infrastructuresFullQuery } from '@/features/admin/infrastructures/infrastructure-api';
import { EntityRef } from '@/features/references/entity-ref';
import { ConfirmDialog } from '@/features/security/confirm-dialog';
import { saveBlob } from '@/lib/download';
import {
  createManagedKdc,
  createServicePrincipal,
  deleteKdcPrincipal,
  deleteManagedKdc,
  downloadKeytab,
  kdcPrincipalsQuery,
  kerberosKeys,
  managedKdcQuery,
  restoreKdcPrincipal,
  rotateKdcPrincipal,
  updateSsoUsers,
  type KerberosPrincipal,
  type ManagedKdc,
} from './kerberos-api';
import {
  defaultRealm,
  isKdcMissing,
  KDC_STATE_TONE,
  kdcInfrastructureCatalog,
  kdcState,
  kerberosFailure,
  memberOfSubject,
  principalActions,
  principalSortValue,
  REALM,
  servicePrincipalProblem,
} from './kerberos-model';
import { isKerberosTab, type KerberosTab } from './kerberos-tabs';
import { RealmsTab } from './realms-tab';

const ADMIN = { permission: '/tenant/admin' } as const;

function Fact({ label, children, testId }: { label: string; children: ReactNode; testId: string }) {
  return (
    <div className="min-w-0 space-y-1" data-testid={testId}>
      <dt className="text-caption text-muted-foreground uppercase">{label}</dt>
      <dd className="text-body break-all text-foreground">{children}</dd>
    </div>
  );
}

/** Le texte d'un refus de formulaire : le code nommé du KDC, sinon celui de l'infrastructure (traduit d'office). */
const formServerError =
  (t: TFunction) =>
  (error: ApiError): { fields?: Record<string, string>; message?: string } => {
    if (error.status === 501) return { message: t('kerberos.codes.feature_disabled') };
    if (error.code === 'INFRASTRUCTURE_WORKLOAD_UNSUPPORTED')
      return {
        fields: { infrastructure: t('kerberos.create.workloadUnsupportedField') },
        message: t('kerberos.create.workloadUnsupported'),
      };
    return { message: kerberosFailure(t, error) };
  };

/**
 * Administration Kerberos du locataire (ADR 0114) — `/$tenant/kerberos`, deux onglets (`?tab=`) :
 *   - « KDC géré » (KG1, KG2 ; écran KG2e) : l'état du KDC (realm, état lu du cluster, infrastructure, adresse), sa
 *     création ou sa suppression, l'interrupteur `sso_users`, les principaux (utilisateurs, services, runs) ;
 *   - « Realms » (lot K2) : les realms des KDC que les runs joignent, et le realm du KDC géré en lecture seule.
 *
 * Aucune keytab de run, aucun certificat d'utilisateur ne passe par cet écran : le certificat PKINIT d'un membre se
 * demande depuis SON poste (`graal kinit`), et sa carte « Kerberos » est dans son profil.
 */
export function KerberosAdminPage({
  tenantId,
  tab = 'kdc',
  onTabChange = () => undefined,
}: {
  tenantId: string;
  tab?: KerberosTab;
  onTabChange?: (tab: KerberosTab) => void;
}) {
  const { t } = useTranslation();
  const tabs: DetailTab[] = [
    { id: 'kdc', label: t('kerberosK2.tabs.kdc'), content: () => <KdcTab tenantId={tenantId} /> },
    { id: 'realms', label: t('kerberosK2.tabs.realms'), content: () => <RealmsTab tenantId={tenantId} /> },
  ];
  return (
    <ResourceDetailPage
      title={t('kerberos.title')}
      description={t('kerberos.subtitle')}
      state={{ isPending: false, found: true }}
      tabs={tabs}
      activeTab={tab}
      onTabChange={(next) => onTabChange(isKerberosTab(next) ? next : 'kdc')}
      testId="kerberos-admin"
    />
  );
}

/** L'onglet « KDC géré » (écran KG2e). */
function KdcTab({ tenantId }: { tenantId: string }) {
  const kdc = useQuery(managedKdcQuery(tenantId));

  if (kdc.isPending) {
    return (
      <Frame>
        <ResourceState kind="loading" rows={4} />
      </Frame>
    );
  }
  if (kdc.error) {
    if (isKdcMissing(kdc.error)) {
      return (
        <Frame>
          <CreateKdc tenantId={tenantId} />
        </Frame>
      );
    }
    return (
      <Frame>
        <KdcProblem error={kdc.error} />
      </Frame>
    );
  }
  return (
    <Frame>
      <KdcSummary tenantId={tenantId} kdc={kdc.data} />
      <SsoUsers tenantId={tenantId} kdc={kdc.data} />
      <Principals tenantId={tenantId} kdc={kdc.data} />
    </Frame>
  );
}

function KdcProblem({ error }: { error: unknown }) {
  const { t } = useTranslation();
  const kind = classifyError(error);
  return (
    <ResourceState
      kind={kind}
      {...(kind === 'unavailable'
        ? { title: t('kerberos.unavailable.title'), description: t('kerberos.unavailable.description') }
        : {})}
      detail={errorDetail(error)}
      error={error}
    />
  );
}

function Frame({ children }: { children: ReactNode }) {
  return (
    <div className="max-w-5xl space-y-6" data-testid="kerberos-page">
      {children}
    </div>
  );
}

// --- création -------------------------------------------------------------------------------------------------------

function CreateKdc({ tenantId }: { tenantId: string }) {
  const { t } = useTranslation();
  const queryClient = useQueryClient();
  const infrastructures = useQuery(infrastructuresFullQuery(tenantId));
  const catalog = kdcInfrastructureCatalog(infrastructures.data);
  const resource = { type: 'tenant', id: tenantId } as const;
  const refused = catalog.refused
    .map((item) =>
      t('managedWarehouse.refusedItem', {
        name: item.name,
        reason: t(`managedWarehouse.refusals.${item.reason}`),
      }),
    )
    .join(', ');
  const fields: FieldSpec[] = [
    {
      name: 'infrastructure',
      kind: 'select',
      label: t('kerberos.create.infrastructure'),
      required: true,
      description: `${t('kerberos.create.infrastructureHelp')}${
        refused ? ` ${t('managedWarehouse.refused', { list: refused })}` : ''
      }`,
      options: catalog.selectable.map((item) => ({
        value: item.id,
        label: t('managedWarehouse.infrastructureOption', { name: item.name, namespace: item.namespace }),
      })),
      wide: true,
    },
    {
      name: 'realm',
      kind: 'text',
      label: t('kerberos.create.realm'),
      description: t('kerberos.create.realmHelp', { realm: defaultRealm(tenantId) }),
      placeholder: defaultRealm(tenantId),
      wide: true,
    },
  ];
  const schema = z.record(z.string(), z.unknown()).superRefine((values, context) => {
    const infrastructure = values['infrastructure'];
    if (typeof infrastructure !== 'string' || infrastructure === '')
      context.addIssue({ code: 'custom', path: ['infrastructure'], message: 'required' });
    const realm = typeof values['realm'] === 'string' ? values['realm'].trim() : '';
    if (realm !== '' && !REALM.test(realm))
      context.addIssue({ code: 'custom', path: ['realm'], message: t('kerberos.create.realmInvalid') });
  });

  return (
    <section className="space-y-4" data-testid="kerberos-create">
      <div className="space-y-1 rounded-xl border bg-surface-1 p-4">
        <h2 className="flex items-center gap-2 text-caption text-muted-foreground uppercase">
          <TicketIcon className="size-3.5" aria-hidden />
          {t('kerberos.create.title')}
        </h2>
        <p className="text-body text-foreground">{t('kerberos.create.description')}</p>
      </div>
      {infrastructures.isPending ? (
        <ResourceState kind="loading" rows={2} />
      ) : catalog.selectable.length === 0 ? (
        <ResourceState
          kind="empty"
          title={t('kerberos.create.noInfrastructure')}
          description={`${t('kerberos.create.infrastructureHelp')}${
            refused ? ` ${t('managedWarehouse.refused', { list: refused })}` : ''
          }`}
        />
      ) : (
        <ResourceForm
          mode="create"
          schema={schema}
          fields={fields}
          initialValues={{ infrastructure: catalog.selectable[0]?.id ?? '', realm: '' }}
          toPayload={(values) => {
            const realm = typeof values['realm'] === 'string' ? values['realm'].trim() : '';
            return {
              infrastructure_id: String(values['infrastructure'] ?? ''),
              ...(realm ? { realm } : {}),
            };
          }}
          onCreate={async (payload) => {
            const created = await createManagedKdc(payload as { infrastructure_id: string; realm?: string });
            toast.success(t('kerberos.create.done', { realm: created.realm ?? '' }));
            queryClient.setQueryData(kerberosKeys.kdc(tenantId), created);
            await queryClient.invalidateQueries({ queryKey: [tenantId, 'kerberos'] });
          }}
          mapServerError={formServerError(t)}
          submitLabel={t('kerberos.create.submit')}
          permission={{ ...ADMIN, resource }}
          testId="kerberos-create-form"
        />
      )}
    </section>
  );
}

// --- état du KDC -----------------------------------------------------------------------------------------------------

function KdcSummary({ tenantId, kdc }: { tenantId: string; kdc: ManagedKdc }) {
  const { t } = useTranslation();
  const queryClient = useQueryClient();
  const [confirm, setConfirm] = useState(false);
  const state = kdcState(kdc.state);
  const resource = { type: 'tenant', id: tenantId } as const;
  const remove = useMutation({
    mutationFn: deleteManagedKdc,
    gcTime: 0,
    onSuccess: async () => {
      setConfirm(false);
      toast.success(t('kerberos.remove.done'));
      // Remis à l'état initial puis relus : la page retombe sur le 404 « aucun KDC » (création).
      await queryClient.resetQueries({ queryKey: [tenantId, 'kerberos'] });
    },
    onError: (error) => {
      setConfirm(false);
      toast.error(kerberosFailure(t, error));
    },
  });
  return (
    <section className="space-y-4 rounded-xl border bg-surface-1 p-4" data-testid="kerberos-summary">
      <div className="flex flex-wrap items-center justify-between gap-2">
        <h2 className="flex items-center gap-2 text-caption text-muted-foreground uppercase">
          <TicketIcon className="size-3.5" aria-hidden />
          {t('kerberos.summary.title')}
        </h2>
        <Can {...ADMIN} resource={resource} mode="disable">
          <Button
            variant="destructive"
            size="sm"
            onClick={() => setConfirm(true)}
            data-testid="kerberos-remove"
          >
            <Trash2Icon aria-hidden />
            {t('kerberos.remove.action')}
          </Button>
        </Can>
      </div>
      <dl className="grid grid-cols-2 gap-4 md:grid-cols-4">
        <Fact label={t('kerberos.summary.realm')} testId="kerberos-realm">
          <span className="font-mono">{kdc.realm}</span>
        </Fact>
        <Fact label={t('kerberos.summary.state')} testId="kerberos-state">
          <Badge variant={KDC_STATE_TONE[state]} data-status={kdc.state ?? ''}>
            {state === 'unknown' && kdc.state ? kdc.state : t(`kerberos.states.${state}`)}
          </Badge>
        </Fact>
        <Fact label={t('kerberos.summary.infrastructure')} testId="kerberos-infrastructure">
          {kdc.infrastructure_id ? (
            <EntityRef tenantId={tenantId} kind="infrastructure" id={kdc.infrastructure_id} />
          ) : (
            '—'
          )}
        </Fact>
        <Fact label={t('kerberos.summary.address')} testId="kerberos-address">
          <span className="font-mono text-table">{kdc.host ? `${kdc.host}:${kdc.port ?? 88}` : '—'}</span>
        </Fact>
      </dl>
      <p className="text-2xs text-muted-foreground">{t('kerberos.summary.help')}</p>
      <ConfirmDialog
        open={confirm}
        onOpenChange={setConfirm}
        title={t('kerberos.remove.title', { realm: kdc.realm ?? '' })}
        description={t('kerberos.remove.confirm')}
        confirmLabel={t('kerberos.remove.action')}
        pending={remove.isPending}
        onConfirm={() => remove.mutate()}
        testId="kerberos-remove-dialog"
      />
    </section>
  );
}

// --- tickets des utilisateurs par SSO --------------------------------------------------------------------------------

function SsoUsers({ tenantId, kdc }: { tenantId: string; kdc: ManagedKdc }) {
  const { t } = useTranslation();
  const queryClient = useQueryClient();
  const resource = { type: 'tenant', id: tenantId } as const;
  const enabled = kdc.sso_users === true;
  const toggle = useMutation({
    mutationFn: (next: boolean) => updateSsoUsers(next),
    gcTime: 0,
    onSuccess: async (updated) => {
      toast.success(updated.sso_users ? t('kerberos.sso.enabled') : t('kerberos.sso.disabled'));
      queryClient.setQueryData(kerberosKeys.kdc(tenantId), updated);
      await queryClient.invalidateQueries({ queryKey: kerberosKeys.principals(tenantId) });
      await queryClient.invalidateQueries({ queryKey: kerberosKeys.clientConfig(tenantId) });
    },
    onError: (error) => toast.error(kerberosFailure(t, error)),
  });
  return (
    <section className="space-y-3 rounded-xl border bg-surface-1 p-4" data-testid="kerberos-sso">
      <div className="flex items-start justify-between gap-4">
        <div className="space-y-1">
          <Label htmlFor="kerberos-sso-users" className="text-body font-medium text-foreground">
            {t('kerberos.sso.label')}
          </Label>
          <p className="text-2xs text-muted-foreground">{t('kerberos.sso.help')}</p>
        </div>
        <div className="flex items-center gap-2">
          {toggle.isPending && <Spinner />}
          <Can {...ADMIN} resource={resource} mode="disable">
            <Switch
              id="kerberos-sso-users"
              checked={enabled}
              disabled={toggle.isPending}
              onCheckedChange={(next) => toggle.mutate(next)}
              data-testid="kerberos-sso-switch"
            />
          </Can>
        </div>
      </div>
      <p className="text-2xs text-muted-foreground" data-testid="kerberos-sso-state">
        {enabled ? t('kerberos.sso.onNote') : t('kerberos.sso.offNote')}{' '}
        <Link
          to="/$tenant/me"
          params={{ tenant: tenantId }}
          search={{ tab: 'kerberos' }}
          className="text-signal-text underline underline-offset-2"
        >
          {t('kerberos.sso.memberCard')}
        </Link>
      </p>
    </section>
  );
}

// --- principaux ------------------------------------------------------------------------------------------------------

type Pending = { kind: 'remove' | 'revoke'; principal: KerberosPrincipal };

function Principals({ tenantId, kdc }: { tenantId: string; kdc: ManagedKdc }) {
  const { t } = useTranslation();
  const queryClient = useQueryClient();
  const principals = useQuery(kdcPrincipalsQuery(tenantId));
  const members = useQuery(membersQuery(tenantId));
  const [pending, setPending] = useState<Pending | undefined>(undefined);
  const resource = { type: 'tenant', id: tenantId } as const;
  const items = [...(principals.data ?? [])].sort((a, b) =>
    principalSortValue(a).localeCompare(principalSortValue(b)),
  );

  const refresh = () => queryClient.invalidateQueries({ queryKey: kerberosKeys.principals(tenantId) });
  const remove = useMutation({
    mutationFn: (principal: KerberosPrincipal) => deleteKdcPrincipal(principal.id ?? ''),
    gcTime: 0,
    onSuccess: async (_, principal) => {
      setPending(undefined);
      toast.success(
        principal.kind === 'user'
          ? t('kerberos.principals.revoked', { name: principal.principal ?? principal.name ?? '' })
          : t('kerberos.principals.removed', { name: principal.principal ?? principal.name ?? '' }),
      );
      await refresh();
    },
    onError: (error) => {
      setPending(undefined);
      toast.error(kerberosFailure(t, error));
    },
  });
  // KG2c : un membre révoqué revient dans le KDC (même principal, même nom), sous le plafond de 500 membres.
  const restore = useMutation({
    mutationFn: (principal: KerberosPrincipal) => restoreKdcPrincipal(principal.id ?? ''),
    gcTime: 0,
    onSuccess: async (restored) => {
      toast.success(t('kerberos.principals.restored', { name: restored.principal ?? restored.name ?? '' }));
      await refresh();
    },
    onError: (error) => toast.error(kerberosFailure(t, error)),
  });
  const rotate = useMutation({
    mutationFn: (principal: KerberosPrincipal) => rotateKdcPrincipal(principal.id ?? ''),
    gcTime: 0,
    onSuccess: async (updated) => {
      toast.success(
        t('kerberos.principals.rotated', { name: updated.principal ?? '', kvno: updated.kvno ?? 0 }),
      );
      await refresh();
    },
    onError: (error) => toast.error(kerberosFailure(t, error)),
  });
  const keytab = useMutation({
    mutationFn: async (principal: KerberosPrincipal) => {
      const blob = await downloadKeytab(principal.id ?? '');
      saveBlob(blob, `${(principal.name ?? 'principal').replace(/[^A-Za-z0-9._-]/gu, '_')}.keytab`);
    },
    gcTime: 0,
    onError: (error) => toast.error(kerberosFailure(t, error)),
  });

  const columns: ListColumn<KerberosPrincipal>[] = [
    {
      id: 'principal',
      header: t('kerberos.principals.columns.principal'),
      sortValue: principalSortValue,
      cell: (row) => <span className="font-mono text-table">{row.principal ?? row.name}</span>,
    },
    {
      id: 'kind',
      header: t('kerberos.principals.columns.kind'),
      sortValue: (row) => row.kind ?? '',
      cell: (row) => (
        <span className="inline-flex items-center gap-1">
          <Badge variant={row.kind === 'user' ? 'outline' : 'secondary'} data-kind={row.kind ?? ''}>
            {row.kind ? t(`kerberos.kinds.${row.kind}`) : '—'}
          </Badge>
          {row.retired && (
            <Badge variant="secondary" data-retired="true">
              <UserXIcon aria-hidden />
              {t('kerberos.principals.revokedBadge')}
            </Badge>
          )}
        </span>
      ),
    },
    {
      id: 'owner',
      header: t('kerberos.principals.columns.owner'),
      cell: (row) => <PrincipalOwner tenantId={tenantId} principal={row} members={members.data} />,
    },
    {
      id: 'kvno',
      header: t('kerberos.principals.columns.kvno'),
      align: 'end',
      sortValue: (row) => row.kvno ?? 0,
      cell: (row) => (
        <span className="font-mono text-table">{row.kind === 'user' ? '—' : (row.kvno ?? '—')}</span>
      ),
    },
  ];

  return (
    <section className="space-y-4" data-testid="kerberos-principals">
      <ResourceListPage<KerberosPrincipal>
        title={t('kerberos.principals.title')}
        description={t('kerberos.principals.help', { realm: kdc.realm ?? '' })}
        state={{
          isPending: principals.isPending,
          error: principals.error,
          data: principals.data
            ? { items, total: items.length, page: 0, size: items.length, pages: 1 }
            : undefined,
        }}
        columns={columns}
        rowKey={(row) => row.id ?? row.name ?? ''}
        rowActions={(row) => {
          const actions = principalActions(row.kind, row.retired === true);
          return (
            <div className="flex items-center justify-end gap-1">
              {actions.keytab && (
                <Can {...ADMIN} resource={resource} mode="disable">
                  <Button
                    variant="ghost"
                    size="icon-sm"
                    disabled={keytab.isPending}
                    onClick={() => keytab.mutate(row)}
                    aria-label={t('kerberos.principals.keytabLabel', { name: row.principal ?? '' })}
                    title={t('kerberos.principals.keytab')}
                    data-testid={`kerberos-keytab-${row.id ?? ''}`}
                  >
                    <DownloadIcon aria-hidden />
                  </Button>
                </Can>
              )}
              {actions.rotate && (
                <Can {...ADMIN} resource={resource} mode="disable">
                  <Button
                    variant="ghost"
                    size="icon-sm"
                    disabled={rotate.isPending}
                    onClick={() => rotate.mutate(row)}
                    aria-label={t('kerberos.principals.rotateLabel', { name: row.principal ?? '' })}
                    title={t('kerberos.principals.rotate')}
                    data-testid={`kerberos-rotate-${row.id ?? ''}`}
                  >
                    <RotateCwIcon aria-hidden />
                  </Button>
                </Can>
              )}
              {actions.remove && (
                <Can {...ADMIN} resource={resource} mode="disable">
                  <Button
                    variant="ghost"
                    size="icon-sm"
                    onClick={() => setPending({ kind: 'remove', principal: row })}
                    aria-label={t('kerberos.principals.removeLabel', { name: row.principal ?? '' })}
                    title={t('kerberos.principals.remove')}
                    data-testid={`kerberos-remove-${row.id ?? ''}`}
                  >
                    <Trash2Icon aria-hidden />
                  </Button>
                </Can>
              )}
              {actions.revoke && (
                <Can {...ADMIN} resource={resource} mode="disable">
                  <Button
                    variant="ghost"
                    size="icon-sm"
                    onClick={() => setPending({ kind: 'revoke', principal: row })}
                    aria-label={t('kerberos.principals.revokeLabel', { name: row.principal ?? '' })}
                    title={t('kerberos.principals.revoke')}
                    data-testid={`kerberos-revoke-${row.id ?? ''}`}
                  >
                    <UserXIcon aria-hidden />
                  </Button>
                </Can>
              )}
              {actions.restore && (
                <Can {...ADMIN} resource={resource} mode="disable">
                  <Button
                    variant="ghost"
                    size="icon-sm"
                    disabled={restore.isPending}
                    onClick={() => restore.mutate(row)}
                    aria-label={t('kerberos.principals.restoreLabel', { name: row.principal ?? '' })}
                    title={t('kerberos.principals.restore')}
                    data-testid={`kerberos-restore-${row.id ?? ''}`}
                  >
                    <UserCheckIcon aria-hidden />
                  </Button>
                </Can>
              )}
            </div>
          );
        }}
        filters={[
          {
            id: 'kind',
            label: t('kerberos.principals.columns.kind'),
            options: (['user', 'service', 'run'] as const).map((kind) => ({
              value: kind,
              label: t(`kerberos.kinds.${kind}`),
            })),
            match: (row, value) => row.kind === value,
          },
        ]}
        search={{
          placeholder: t('kerberos.principals.search'),
          text: (row) => `${row.principal ?? ''} ${row.name ?? ''}`,
        }}
        pagination={{ mode: 'client', size: 20 }}
        empty={{
          title: t('kerberos.principals.empty.title'),
          description: t('kerberos.principals.empty.description'),
        }}
        testId="kerberos-principals-list"
      />
      <p className="text-2xs text-muted-foreground" data-testid="kerberos-revoked-note">
        {t('kerberos.principals.revokedNote')}
      </p>

      <AddServicePrincipal tenantId={tenantId} realm={kdc.realm} />

      <ConfirmDialog
        open={pending !== undefined}
        onOpenChange={(open) => (open ? undefined : setPending(undefined))}
        title={
          pending?.kind === 'revoke'
            ? t('kerberos.principals.revokeTitle', { name: pending.principal.principal ?? '' })
            : t('kerberos.principals.removeTitle', { name: pending?.principal.principal ?? '' })
        }
        description={
          pending?.kind === 'revoke'
            ? t('kerberos.principals.revokeConfirm')
            : t('kerberos.principals.removeConfirm')
        }
        confirmLabel={
          pending?.kind === 'revoke' ? t('kerberos.principals.revoke') : t('kerberos.principals.remove')
        }
        pending={remove.isPending}
        onConfirm={() => (pending ? remove.mutate(pending.principal) : undefined)}
        testId="kerberos-principal-dialog"
      />
    </section>
  );
}

/** À qui est un principal : le membre (utilisateur), le projet (run), ou rien (service, déclaré par un admin). */
function PrincipalOwner({
  tenantId,
  principal,
  members,
}: {
  tenantId: string;
  principal: KerberosPrincipal;
  members: ContractMember[] | undefined;
}) {
  const { t } = useTranslation();
  if (principal.kind === 'run' && principal.project_id)
    return <EntityRef tenantId={tenantId} kind="project" id={principal.project_id} />;
  if (principal.kind === 'user') {
    const member = memberOfSubject(members, principal.user_subject);
    if (member?.id) return <EntityRef tenantId={tenantId} kind="user" id={member.id} />;
    return (
      <span className="font-mono text-2xs text-muted-foreground" title={t('kerberos.principals.subject')}>
        {principal.user_subject ?? '—'}
      </span>
    );
  }
  return <span className="text-muted-foreground">{t('kerberos.principals.declared')}</span>;
}

function AddServicePrincipal({ tenantId, realm }: { tenantId: string; realm: string | undefined }) {
  const { t } = useTranslation();
  const queryClient = useQueryClient();
  // Un principal déclaré : le formulaire repart vide (une nouvelle clé de rendu).
  const [round, setRound] = useState(0);
  const resource = { type: 'tenant', id: tenantId } as const;
  const schema = z.record(z.string(), z.unknown()).superRefine((values, context) => {
    const name = typeof values['name'] === 'string' ? values['name'].trim() : '';
    if (name === '') {
      context.addIssue({ code: 'custom', path: ['name'], message: 'required' });
      return;
    }
    const problem = servicePrincipalProblem(name);
    if (problem)
      context.addIssue({
        code: 'custom',
        path: ['name'],
        message: t(`kerberos.service.problems.${problem}`),
      });
  });
  return (
    <section className="space-y-3" data-testid="kerberos-add-service">
      <h2 className="flex items-center gap-2 text-caption text-muted-foreground uppercase">
        <KeyRoundIcon className="size-3.5" aria-hidden />
        {t('kerberos.service.title')}
      </h2>
      <p className="text-2xs text-muted-foreground">{t('kerberos.service.help', { realm: realm ?? '' })}</p>
      <ResourceForm
        key={round}
        mode="create"
        schema={schema}
        fields={[
          {
            name: 'name',
            kind: 'text',
            label: t('kerberos.service.name'),
            placeholder: 'hive/metastore.example.internal',
            description: t('kerberos.service.nameHelp'),
            required: true,
            wide: true,
          },
        ]}
        initialValues={{ name: '' }}
        toPayload={(values) => ({ name: String(values['name'] ?? '').trim() })}
        onCreate={async (payload) => {
          const created = await createServicePrincipal((payload as { name: string }).name);
          toast.success(t('kerberos.service.created', { name: created.principal ?? created.name ?? '' }));
          setRound((value) => value + 1);
          await queryClient.invalidateQueries({ queryKey: kerberosKeys.principals(tenantId) });
        }}
        mapServerError={(error) => {
          if (error.status === 501) return { message: t('kerberos.codes.feature_disabled') };
          return {
            fields: { name: t('kerberos.service.refusedField') },
            message: kerberosFailure(t, error),
          };
        }}
        submitLabel={t('kerberos.service.submit')}
        permission={{ ...ADMIN, resource }}
        testId="kerberos-service-form"
      />
    </section>
  );
}
