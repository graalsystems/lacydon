// SPDX-License-Identifier: Apache-2.0
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import { Link } from '@tanstack/react-router';
import type { TFunction } from 'i18next';
import { GlobeIcon, PencilIcon, PlusIcon, Trash2Icon } from 'lucide-react';
import { useState } from 'react';
import { useTranslation } from 'react-i18next';
import { toast } from 'sonner';
import { z } from 'zod';
import {
  asPage,
  Can,
  ResourceForm,
  ResourceListPage,
  ResourceState,
  type FieldSpec,
  type FormValues,
  type ListColumn,
} from '@/components/patterns';
import { Badge } from '@/components/ui/badge';
import { Button } from '@/components/ui/button';
import { Dialog, DialogContent, DialogDescription, DialogHeader, DialogTitle } from '@/components/ui/dialog';
import { ConfirmDialog } from '@/features/security/confirm-dialog';
import { dynamicT, k2FormError, k2Failure, k2Reason } from './k2-errors';
import {
  createRealm,
  deleteRealm,
  patchRealm,
  realmKeys,
  realmsQuery,
  REALM_ENCTYPES,
  type KerberosRealm,
} from './realm-api';
import {
  enctypeField,
  formatLifetime,
  managedRealmOf,
  MIN_LIFETIME,
  realmIssues,
  realmSortValue,
  realmValues,
  toRealmEdit,
  toRealmInput,
} from './realm-model';

const ADMIN = '/tenant/admin';

/** The state of a switched-off feature (named 501): its translated title and description, in a neutral tone. */
export function K2Unavailable({ error, testId }: { error: unknown; testId?: string }) {
  const { t } = useTranslation();
  const reason = k2Reason(error) ?? 'unknown';
  return (
    <div data-testid={testId} data-reason={reason}>
      <ResourceState
        kind="unavailable"
        title={t(`kerberosK2.reasons.${reason}.title`)}
        description={t(`kerberosK2.reasons.${reason}.description`)}
      />
    </div>
  );
}

function realmFormFields(t: TFunction, mode: 'create' | 'edit'): FieldSpec[] {
  const form = (key: string) => dynamicT(t)(`kerberosK2.realms.form.${key}`);
  return [
    ...(mode === 'create'
      ? ([
          {
            name: 'name',
            kind: 'text',
            label: form('name'),
            description: form('nameHelp'),
            placeholder: 'AD.EXAMPLE.COM',
            required: true,
            wide: true,
          },
        ] satisfies FieldSpec[])
      : []),
    {
      name: 'kdcs',
      kind: 'list',
      label: form('kdcs'),
      description: form('kdcsHelp'),
      required: true,
      wide: true,
    },
    ...REALM_ENCTYPES.map((enctype, index): FieldSpec => ({
      name: enctypeField(enctype),
      kind: 'switch',
      label: dynamicT(t)(`kerberosK2.realms.form.enctypes.${enctype}`),
      ...(index === 0 ? { description: form('enctypesHelp') } : {}),
    })),
    {
      name: 'domainRealm',
      kind: 'list',
      label: form('domainRealm'),
      description: form('domainRealmHelp'),
      wide: true,
    },
    {
      name: 'capaths',
      kind: 'rows',
      label: form('capaths'),
      description: form('capathsHelp'),
      wide: true,
      max: 20,
      columns: [
        {
          name: 'target',
          label: form('capathsTarget'),
          kind: 'text',
          mono: true,
          placeholder: 'ENERGIE-DEMO.GRAAL',
        },
        { name: 'via', label: form('capathsVia'), kind: 'text', mono: true, placeholder: '.' },
      ],
    },
    {
      name: 'ticketLifetime',
      kind: 'number',
      label: form('ticketLifetime'),
      description: form('lifetimeHelp'),
      min: MIN_LIFETIME,
    },
    {
      name: 'renewLifetime',
      kind: 'number',
      label: form('renewLifetime'),
      description: form('lifetimeHelp'),
      min: MIN_LIFETIME,
    },
    { name: 'description', kind: 'textarea', label: form('descriptionField'), rows: 2, wide: true },
  ];
}

function realmSchema(
  t: TFunction,
  context: { mode: 'create' | 'edit'; managedRealm?: string | undefined; declared?: readonly string[] },
) {
  return z.record(z.string(), z.unknown()).superRefine((values, issueContext) => {
    for (const issue of realmIssues(values as FormValues, context))
      issueContext.addIssue({
        code: 'custom',
        path: [issue.path],
        message:
          issue.key === 'required'
            ? 'required'
            : dynamicT(t)(`kerberosK2.realms.form.problems.${issue.key}`, issue.params),
      });
  });
}

type Editing = { mode: 'create' } | { mode: 'edit'; realm: KerberosRealm };

/**
 * "Realms" tab of `/$tenant/kerberos` (ADR 0114, lot K2): the declared realms of the tenant and, if it exists, the
 * realm of the managed KDC (read-only projection, link to the "Managed KDC" tab). Declaring, modifying (JSON Patch)
 * and deleting (confirmed; 409 `KERBEROS_REALM_IN_USE` translated) require `/tenant/admin`.
 */
export function RealmsTab({ tenantId }: { tenantId: string }) {
  const { t } = useTranslation();
  const queryClient = useQueryClient();
  const realms = useQuery(realmsQuery(tenantId));
  const [editing, setEditing] = useState<Editing | undefined>(undefined);
  const [removing, setRemoving] = useState<KerberosRealm | undefined>(undefined);
  const resource = { type: 'tenant', id: tenantId } as const;
  const items = [...(realms.data ?? [])].sort((a, b) => realmSortValue(a).localeCompare(realmSortValue(b)));
  const managedRealm = managedRealmOf(realms.data)?.name;
  const declared = items.filter((realm) => !realm.managed).map((realm) => realm.name ?? '');
  const refresh = () => queryClient.invalidateQueries({ queryKey: realmKeys.all(tenantId) });

  const remove = useMutation({
    mutationFn: (realm: KerberosRealm) => deleteRealm(realm.id ?? ''),
    gcTime: 0,
    onSuccess: async (_, realm) => {
      setRemoving(undefined);
      toast.success(t('kerberosK2.realms.removed', { name: realm.name ?? '' }));
      await refresh();
    },
    onError: (error) => {
      setRemoving(undefined);
      toast.error(k2Failure(t, error));
    },
  });

  if (realms.error && k2Reason(realms.error))
    return <K2Unavailable error={realms.error} testId="realms-unavailable" />;

  const columns: ListColumn<KerberosRealm>[] = [
    {
      id: 'name',
      header: t('kerberosK2.realms.columns.name'),
      sortValue: realmSortValue,
      cell: (realm) => <span className="font-mono text-table text-foreground">{realm.name}</span>,
    },
    {
      id: 'origin',
      header: t('kerberosK2.realms.columns.origin'),
      cell: (realm) =>
        realm.managed ? (
          <span className="inline-flex flex-wrap items-center gap-2">
            <Badge variant="info" data-managed="true">
              {t('kerberosK2.realms.managed')}
            </Badge>
            <Link
              to="/$tenant/kerberos"
              params={{ tenant: tenantId }}
              search={{}}
              className="text-2xs text-signal-text underline underline-offset-2"
              aria-label={t('kerberosK2.realms.managedLinkLabel', { name: realm.name ?? '' })}
              data-testid={`realm-kdc-link-${realm.id ?? ''}`}
            >
              {t('kerberosK2.realms.managedLink')}
            </Link>
          </span>
        ) : (
          <Badge variant="secondary">{t('kerberosK2.realms.declared')}</Badge>
        ),
    },
    {
      id: 'kdcs',
      header: t('kerberosK2.realms.columns.kdcs'),
      cell: (realm) => (
        <span className="flex flex-col font-mono text-2xs text-muted-foreground">
          {(realm.kdcs ?? []).map((kdc) => (
            <span key={kdc}>{kdc}</span>
          ))}
        </span>
      ),
    },
    {
      id: 'enctypes',
      header: t('kerberosK2.realms.columns.enctypes'),
      cell: (realm) =>
        realm.enctypes?.length ? (
          <span className="flex flex-col font-mono text-2xs text-muted-foreground">
            {realm.enctypes.map((enctype) => (
              <span key={enctype}>{enctype}</span>
            ))}
          </span>
        ) : (
          <span className="text-muted-foreground">{t('kerberosK2.realms.defaultEnctypes')}</span>
        ),
    },
    {
      id: 'domainRealm',
      header: t('kerberosK2.realms.columns.domainRealm'),
      cell: (realm) => (
        <span className="flex flex-col font-mono text-2xs text-muted-foreground">
          {(realm.domain_realm ?? []).length === 0
            ? '—'
            : (realm.domain_realm ?? []).map((entry) => <span key={entry}>{entry}</span>)}
          {Object.entries(realm.capaths ?? {}).map(([target, via]) => (
            <span key={`capath-${target}`}>{`→ ${target} (${via})`}</span>
          ))}
        </span>
      ),
    },
    {
      id: 'lifetimes',
      header: t('kerberosK2.realms.columns.lifetimes'),
      cell: (realm) => (
        <span className="flex flex-col text-2xs whitespace-nowrap text-muted-foreground">
          <span>
            {t('kerberosK2.realms.lifetimeTicket', {
              value: formatLifetime(realm.ticket_lifetime) ?? t('kerberosK2.realms.defaultLifetime'),
            })}
          </span>
          <span>
            {t('kerberosK2.realms.lifetimeRenew', {
              value: formatLifetime(realm.renew_lifetime) ?? t('kerberosK2.realms.defaultLifetime'),
            })}
          </span>
        </span>
      ),
    },
  ];

  return (
    <section className="space-y-4" data-testid="kerberos-realms">
      <ResourceListPage<KerberosRealm>
        title={t('kerberosK2.realms.title')}
        description={t('kerberosK2.realms.help')}
        state={{
          isPending: realms.isPending,
          error: realms.error,
          data: asPage(realms.data ? items : undefined),
        }}
        columns={columns}
        rowKey={(realm) => realm.id ?? realm.name ?? ''}
        rowActions={(realm) =>
          realm.managed ? (
            <span className="text-2xs text-muted-foreground">{t('kerberosK2.realms.managedNote')}</span>
          ) : (
            <div className="flex items-center justify-end gap-1">
              <Can permission={ADMIN} resource={resource} mode="disable">
                <Button
                  variant="ghost"
                  size="icon-sm"
                  onClick={() => setEditing({ mode: 'edit', realm })}
                  aria-label={t('kerberosK2.realms.editLabel', { name: realm.name ?? '' })}
                  title={t('kerberosK2.realms.edit')}
                  data-testid={`realm-edit-${realm.id ?? ''}`}
                >
                  <PencilIcon aria-hidden />
                </Button>
              </Can>
              <Can permission={ADMIN} resource={resource} mode="disable">
                <Button
                  variant="ghost"
                  size="icon-sm"
                  onClick={() => setRemoving(realm)}
                  aria-label={t('kerberosK2.realms.removeLabel', { name: realm.name ?? '' })}
                  title={t('kerberosK2.realms.remove')}
                  data-testid={`realm-remove-${realm.id ?? ''}`}
                >
                  <Trash2Icon aria-hidden />
                </Button>
              </Can>
            </div>
          )
        }
        search={{
          placeholder: t('kerberosK2.realms.search'),
          text: (realm) =>
            `${realm.name ?? ''} ${(realm.kdcs ?? []).join(' ')} ${(realm.domain_realm ?? []).join(' ')}`,
        }}
        pagination={{ mode: 'client', size: 20 }}
        primaryAction={{
          label: t('kerberosK2.realms.new'),
          icon: PlusIcon,
          onClick: () => setEditing({ mode: 'create' }),
          permission: ADMIN,
          resource,
        }}
        empty={{
          title: t('kerberosK2.realms.empty.title'),
          description: t('kerberosK2.realms.empty.description'),
        }}
        testId="kerberos-realms-list"
      />

      <Dialog
        open={editing !== undefined}
        onOpenChange={(open) => (open ? undefined : setEditing(undefined))}
      >
        <DialogContent data-testid="realm-dialog" className="max-h-[90vh] overflow-y-auto sm:max-w-2xl">
          <DialogHeader>
            <DialogTitle className="flex items-center gap-2">
              <GlobeIcon className="size-4" aria-hidden />
              {editing?.mode === 'edit'
                ? t('kerberosK2.realms.form.editTitle', { name: editing.realm.name ?? '' })
                : t('kerberosK2.realms.form.createTitle')}
            </DialogTitle>
            <DialogDescription>{t('kerberosK2.realms.form.description')}</DialogDescription>
          </DialogHeader>
          {editing?.mode === 'create' && (
            <ResourceForm
              mode="create"
              schema={realmSchema(t, { mode: 'create', managedRealm, declared })}
              fields={realmFormFields(t, 'create')}
              initialValues={realmValues()}
              toPayload={toRealmInput}
              onCreate={async (payload) => {
                const created = await createRealm(payload as ReturnType<typeof toRealmInput>);
                toast.success(t('kerberosK2.realms.created', { name: created.name ?? '' }));
                setEditing(undefined);
                await refresh();
              }}
              onCancel={() => setEditing(undefined)}
              mapServerError={k2FormError(t)}
              submitLabel={t('kerberosK2.realms.form.submit')}
              permission={{ permission: ADMIN, resource }}
              testId="realm-form"
            />
          )}
          {editing?.mode === 'edit' && (
            <ResourceForm
              mode="edit"
              original={editing.realm}
              schema={realmSchema(t, { mode: 'edit' })}
              fields={realmFormFields(t, 'edit')}
              initialValues={realmValues(editing.realm)}
              toPayload={(values) => toRealmEdit(editing.realm, values)}
              onPatch={async (operations) => {
                const saved = await patchRealm(editing.realm.id ?? '', operations);
                toast.success(t('kerberosK2.realms.saved', { name: saved.name ?? editing.realm.name ?? '' }));
                setEditing(undefined);
                await refresh();
              }}
              onCancel={() => setEditing(undefined)}
              mapServerError={k2FormError(t)}
              permission={{ permission: ADMIN, resource }}
              testId="realm-form"
            />
          )}
        </DialogContent>
      </Dialog>

      <ConfirmDialog
        open={removing !== undefined}
        onOpenChange={(open) => (open ? undefined : setRemoving(undefined))}
        title={t('kerberosK2.realms.removeTitle', { name: removing?.name ?? '' })}
        description={t('kerberosK2.realms.removeConfirm')}
        confirmLabel={t('kerberosK2.realms.remove')}
        pending={remove.isPending}
        onConfirm={() => (removing ? remove.mutate(removing) : undefined)}
        testId="realm-remove-dialog"
      />
    </section>
  );
}
