// SPDX-License-Identifier: Apache-2.0
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import { LockIcon } from 'lucide-react';
import type { TFunction } from 'i18next';
import { useTranslation } from 'react-i18next';
import { toast } from 'sonner';
import type { ContractAuditLog } from '@/api/contract';
import { queryKeys } from '@/api/queries';
import {
  asPage,
  ResourceDetailPage,
  ResourceForm,
  ResourceListPage,
  type DetailTab,
  type ListColumn,
} from '@/components/patterns';
import { Badge } from '@/components/ui/badge';
import { DefinitionList, DefinitionRow } from '@/features/data/definition';
import { formatDate } from '@/features/data/format';
import { formatRelative } from '@/lib/format';
import {
  accessHref,
  accessKeys,
  deleteMember,
  memberAuditQuery,
  memberName,
  memberQuery,
  patchMember,
  type ContractMember,
} from '../access-api';
import { memberEditSchema, memberFields, toMemberEditPayload } from '../access-forms';
import { MEMBER_TABS, type MemberTab } from '../access-tabs';
import { PrincipalRights } from '../assignment-lists';
import { DeleteAction } from '../delete-action';
import { UserTokensSection } from '../personal-tokens/user-tokens-section';
import { isScimMember } from '../scim/scim-api';
import { ScimBadge } from '../scim/scim-badge';

/**
 * User — detail (porting README #4). Tabs: summary, definition (`PATCH /users/{id}`),
 * permissions (their assignments, revocable), activity (`GET /users/{id}/auditlogs`: their sign-ins).
 * A locked account cannot be deleted (`UserManager#deleteUserById` → `USER_LOCKED`): the action
 * is not offered.
 */
export function MemberDetailPage({
  tenantId,
  userId,
  tab,
  onTabChange,
}: {
  tenantId: string;
  userId: string;
  tab: MemberTab;
  onTabChange: (tab: MemberTab) => void;
}) {
  const { t } = useTranslation();
  const member = useQuery(memberQuery(tenantId, userId));
  const name = member.data ? memberName(member.data) : userId;
  const resource = { type: 'user', id: userId };

  const tabs: DetailTab[] = [
    {
      id: 'summary',
      label: t('access.members.detail.tabs.summary'),
      content: () => (
        <div className="space-y-6">
          <SummaryTab member={member.data} />
          <UserTokensSection tenantId={tenantId} userId={userId} />
        </div>
      ),
    },
    {
      id: 'definition',
      label: t('access.members.detail.tabs.definition'),
      permission: '/user/edit',
      resource,
      content: () => (member.data ? <DefinitionTab tenantId={tenantId} member={member.data} /> : null),
    },
    {
      id: 'rights',
      label: t('access.members.detail.tabs.rights'),
      content: () => <PrincipalRights tenantId={tenantId} principalId={userId} testId="member-rights" />,
    },
    {
      id: 'activity',
      label: t('access.members.detail.tabs.activity'),
      content: () => <ActivityTab tenantId={tenantId} userId={userId} />,
    },
  ];

  return (
    <ResourceDetailPage
      title={name}
      description={member.data?.email ?? member.data?.username}
      status={
        member.data?.locked || isScimMember(member.data) ? (
          <span className="inline-flex items-center gap-1.5">
            {isScimMember(member.data) && <ScimBadge testId="member-scim" />}
            {member.data?.locked && (
              <Badge variant="secondary">
                <LockIcon aria-hidden />
                {t('access.members.locked')}
              </Badge>
            )}
          </span>
        ) : undefined
      }
      backTo={accessHref.members(tenantId)}
      state={{
        isPending: member.isPending,
        error: member.error,
        found: !member.isSuccess || Boolean(member.data?.id),
      }}
      tabs={tabs}
      activeTab={tab}
      onTabChange={(next) => onTabChange(MEMBER_TABS.parse(next))}
      actions={
        member.data?.locked ? undefined : (
          <DeleteAction
            label={t('access.members.detail.delete')}
            confirm={t('access.members.detail.confirmDelete', { name })}
            deleted={t('access.members.detail.deleted', { name })}
            permission="/user/delete"
            resource={resource}
            remove={() => deleteMember(userId)}
            invalidate={[accessKeys.members(tenantId), queryKeys.assignments(tenantId)]}
            backTo={accessHref.members(tenantId)}
            testId="member-delete"
          />
        )
      }
      testId="member-detail"
    />
  );
}

function SummaryTab({ member }: { member: ContractMember | undefined }) {
  const { t, i18n } = useTranslation();
  if (!member) return null;
  return (
    <DefinitionList testId="member-summary">
      <DefinitionRow label={t('access.members.fields.username')}>
        <span className="font-mono text-xs">{member.username ?? '—'}</span>
      </DefinitionRow>
      <DefinitionRow label={t('access.members.fields.email')}>{member.email ?? '—'}</DefinitionRow>
      <DefinitionRow label={t('access.members.fields.firstname')}>{member.firstname ?? '—'}</DefinitionRow>
      <DefinitionRow label={t('access.members.fields.lastname')}>{member.lastname ?? '—'}</DefinitionRow>
      <DefinitionRow label={t('access.members.columns.origin')}>
        {isScimMember(member) ? (
          <span className="inline-flex flex-wrap items-center gap-2">
            <ScimBadge testId="member-summary-scim" />
            <span className="text-2xs text-muted-foreground">{t('access.scim.member.note')}</span>
          </span>
        ) : (
          <span className="text-muted-foreground">{member.origin ?? '—'}</span>
        )}
      </DefinitionRow>
      {isScimMember(member) && typeof member.metadata?.['external_id'] === 'string' && (
        <DefinitionRow label={t('access.scim.member.externalId')}>
          <span className="font-mono text-xs text-muted-foreground" data-testid="member-external-id">
            {member.metadata['external_id']}
          </span>
        </DefinitionRow>
      )}
      <DefinitionRow label={t('access.common.identifier')}>
        <span className="font-mono text-xs text-muted-foreground">{member.id}</span>
      </DefinitionRow>
      <DefinitionRow label={t('access.common.description')}>
        <span className="text-muted-foreground">{member.description ?? '—'}</span>
      </DefinitionRow>
      <DefinitionRow label={t('access.common.created')}>
        <span className="text-muted-foreground">
          {member.created ? formatRelative(new Date(member.created), new Date(), i18n.language) : '—'}
        </span>
      </DefinitionRow>
    </DefinitionList>
  );
}

function DefinitionTab({ tenantId, member }: { tenantId: string; member: ContractMember }) {
  const { t } = useTranslation();
  const queryClient = useQueryClient();
  const save = useMutation({
    mutationFn: (operations: Parameters<typeof patchMember>[1]) => patchMember(member.id ?? '', operations),
    onSuccess: async () => {
      toast.success(t('access.common.saved'));
      await Promise.all([
        queryClient.invalidateQueries({ queryKey: accessKeys.member(tenantId, member.id ?? '') }),
        queryClient.invalidateQueries({ queryKey: accessKeys.members(tenantId) }),
      ]);
    },
  });
  return (
    <div className="max-w-3xl">
      <ResourceForm
        mode="edit"
        original={member}
        schema={memberEditSchema(t)}
        fields={memberFields(t, 'edit')}
        initialValues={{
          firstname: member.firstname ?? '',
          lastname: member.lastname ?? '',
          email: member.email ?? '',
          description: member.description ?? '',
        }}
        toPayload={(values) => toMemberEditPayload(member as Record<string, unknown>, values)}
        onPatch={(operations) => save.mutateAsync(operations)}
        testId="member-definition"
      />
    </div>
  );
}

function ActivityTab({ tenantId, userId }: { tenantId: string; userId: string }) {
  const { t, i18n } = useTranslation();
  const logs = useQuery(memberAuditQuery(tenantId, userId));
  const columns: ListColumn<ContractAuditLog>[] = [
    {
      id: 'when',
      header: t('security.audit.columns.when'),
      sortValue: (entry) => entry.created ?? '',
      cell: (entry) => (
        <span className="whitespace-nowrap text-muted-foreground">
          {formatDate(entry.created, i18n.language)}
        </span>
      ),
    },
    {
      id: 'type',
      header: t('security.audit.columns.type'),
      sortValue: (entry) => entry.type ?? '',
      cell: (entry) => <Badge variant="secondary">{auditType(entry.type, t)}</Badge>,
    },
    {
      id: 'ip',
      header: t('security.audit.columns.ip'),
      cell: (entry) => <span className="font-mono text-xs text-muted-foreground">{entry.ip ?? '—'}</span>,
    },
    {
      id: 'location',
      header: t('security.audit.columns.location'),
      cell: (entry) => (
        <span className="text-muted-foreground">
          {[entry.location?.city, entry.location?.country].filter(Boolean).join(', ') || '—'}
        </span>
      ),
    },
  ];
  return (
    <ResourceListPage<ContractAuditLog>
      title={t('access.members.detail.activityTitle')}
      description={t('security.audit.scopeNote')}
      state={{ isPending: logs.isPending, error: logs.error, data: asPage(logs.data) }}
      columns={columns}
      rowKey={(entry) => `${entry.created ?? ''}-${entry.ip ?? ''}-${entry.type ?? ''}`}
      defaultSort={{ columnId: 'when', direction: 'desc' }}
      pagination={{ mode: 'client', size: 20 }}
      empty={{ title: t('security.audit.empty.title'), description: t('security.audit.empty.description') }}
      testId="member-activity"
    />
  );
}

const AUDIT_TYPES = ['login', 'logout', 'login_error'] as const;
function auditType(type: string | undefined, t: TFunction): string {
  const known = AUDIT_TYPES.find((candidate) => candidate === type);
  return known ? t(`security.audit.types.${known}`) : (type ?? '—');
}
