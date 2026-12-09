// SPDX-License-Identifier: Apache-2.0
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import { useNavigate } from '@tanstack/react-router';
import { FolderSyncIcon, InfoIcon } from 'lucide-react';
import { useTranslation } from 'react-i18next';
import { toast } from 'sonner';
import { queryKeys } from '@/api/queries';
import { PageHeader, ResourceDetailPage, ResourceForm, type DetailTab } from '@/components/patterns';
import { DefinitionList, DefinitionRow } from '@/features/data/definition';
import { formatRelative } from '@/lib/format';
import {
  accessHref,
  accessKeys,
  createGroup,
  deleteGroup,
  groupQuery,
  type ContractGroup,
} from '../access-api';
import { groupFields, groupSchema, toGroupPayload } from '../access-forms';
import { GROUP_TABS, type GroupTab } from '../access-tabs';
import { PrincipalRights } from '../assignment-lists';
import { DeleteAction } from '../delete-action';
import { isScimGroup } from '../scim/scim-api';
import { ScimBadge } from '../scim/scim-badge';

/** Nouveau groupe (porting README #6) : `POST /groups`, nom et description. */
export function GroupCreatePage({ tenantId }: { tenantId: string }) {
  const { t } = useTranslation();
  const navigate = useNavigate();
  const queryClient = useQueryClient();
  const create = useMutation({
    mutationFn: (payload: ReturnType<typeof toGroupPayload>) => createGroup(payload),
    onSuccess: async (group) => {
      toast.success(t('access.groups.created', { name: group.name ?? '' }));
      await queryClient.invalidateQueries({ queryKey: accessKeys.groups(tenantId) });
      await navigate({ to: group.id ? accessHref.group(tenantId, group.id) : accessHref.groups(tenantId) });
    },
  });
  return (
    <div className="mx-auto max-w-3xl space-y-6 px-6 py-5">
      <PageHeader title={t('access.groups.newTitle')} description={t('access.groups.newSubtitle')} />
      <ResourceForm
        mode="create"
        schema={groupSchema}
        fields={groupFields(t)}
        initialValues={{ name: '', description: '' }}
        toPayload={toGroupPayload}
        onCreate={(payload) => create.mutateAsync(payload as ReturnType<typeof toGroupPayload>)}
        onCancel={() => void navigate({ to: accessHref.groups(tenantId) })}
        permission={{ permission: '/group/create', resource: { type: 'tenant', id: tenantId } }}
        testId="group-form"
      />
    </div>
  );
}

/**
 * Groupe — détail (porting README #7). Résumé et droits du groupe (affectations, révocables).
 *
 * Pas d'onglet Membres : le contrat n'a AUCUNE opération d'appartenance (ni lecture, ni ajout, ni
 * retrait), et le RBAC du backend n'évalue pas les groupes (revue FI-16, chantier C15). L'écran le
 * dit en une ligne. Pas d'onglet Définition non plus : `PATCH /groups/{id}` existe au backend mais
 * pas au contrat (addition à inscrire, C7).
 */
export function GroupDetailPage({
  tenantId,
  groupId,
  tab,
  onTabChange,
}: {
  tenantId: string;
  groupId: string;
  tab: GroupTab;
  onTabChange: (tab: GroupTab) => void;
}) {
  const { t } = useTranslation();
  const group = useQuery(groupQuery(tenantId, groupId));
  const name = group.data?.name ?? groupId;
  // ADR 0121 : un groupe SCIM est en lecture seule hors de l'annuaire (409 `GROUP_MANAGED_BY_SCIM`) ; il
  // reçoit des rôles comme tout groupe, l'onglet Droits reste donc ouvert.
  const scim = isScimGroup(group.data);

  const tabs: DetailTab[] = [
    {
      id: 'summary',
      label: t('access.groups.detail.tabs.summary'),
      content: () => <SummaryTab group={group.data} />,
    },
    {
      id: 'rights',
      label: t('access.groups.detail.tabs.rights'),
      content: () => <PrincipalRights tenantId={tenantId} principalId={groupId} testId="group-rights" />,
    },
  ];

  return (
    <ResourceDetailPage
      title={name}
      description={group.data?.description}
      {...(scim ? { status: <ScimBadge testId="group-scim" /> } : {})}
      backTo={accessHref.groups(tenantId)}
      state={{
        isPending: group.isPending,
        error: group.error,
        found: !group.isSuccess || Boolean(group.data?.id),
      }}
      tabs={tabs}
      activeTab={tab}
      onTabChange={(next) => onTabChange(GROUP_TABS.parse(next))}
      actions={
        group.data?.locked || scim ? undefined : (
          <DeleteAction
            label={t('access.groups.detail.delete')}
            confirm={t('access.groups.detail.confirmDelete', { name })}
            deleted={t('access.groups.detail.deleted', { name })}
            permission="/group/delete"
            resource={{ type: 'group', id: groupId }}
            remove={() => deleteGroup(groupId)}
            invalidate={[accessKeys.groups(tenantId), queryKeys.assignments(tenantId)]}
            backTo={accessHref.groups(tenantId)}
            testId="group-delete"
          />
        )
      }
      testId="group-detail"
    />
  );
}

function SummaryTab({ group }: { group: ContractGroup | undefined }) {
  const { t, i18n } = useTranslation();
  if (!group) return null;
  return (
    <div className="space-y-6">
      <DefinitionList testId="group-summary">
        <DefinitionRow label={t('access.groups.fields.name')}>{group.name ?? '—'}</DefinitionRow>
        <DefinitionRow label={t('access.common.identifier')}>
          <span className="font-mono text-xs text-muted-foreground">{group.id}</span>
        </DefinitionRow>
        <DefinitionRow label={t('access.common.description')}>
          <span className="text-muted-foreground">{group.description ?? '—'}</span>
        </DefinitionRow>
        <DefinitionRow label={t('access.common.created')}>
          <span className="text-muted-foreground">
            {group.created ? formatRelative(new Date(group.created), new Date(), i18n.language) : '—'}
          </span>
        </DefinitionRow>
      </DefinitionList>
      {isScimGroup(group) ? (
        <p
          className="flex max-w-2xl items-start gap-2 rounded-lg border bg-surface-1 px-3 py-2 text-control text-muted-foreground"
          data-testid="group-scim-note"
        >
          <FolderSyncIcon className="mt-0.5 size-4 shrink-0" aria-hidden />
          {t('access.scim.group.readOnly')}
        </p>
      ) : (
        <p
          className="flex max-w-2xl items-start gap-2 rounded-lg border bg-surface-1 px-3 py-2 text-control text-muted-foreground"
          data-testid="group-members-note"
        >
          <InfoIcon className="mt-0.5 size-4 shrink-0" aria-hidden />
          {t('access.groups.detail.membersNote')}
        </p>
      )}
    </div>
  );
}
