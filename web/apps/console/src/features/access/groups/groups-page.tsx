// SPDX-License-Identifier: Apache-2.0
import { useQuery } from '@tanstack/react-query';
import { PlusIcon, UsersRoundIcon } from 'lucide-react';
import { useTranslation } from 'react-i18next';
import { assignmentsQuery } from '@/api/queries';
import { activeRows } from '@/features/security/expiry';
import { asPage, ResourceListPage, type ListColumn } from '@/components/patterns';
import { formatRelative } from '@/lib/format';
import { accessHref, groupsQuery, type ContractGroup } from '../access-api';
import { isScimGroup } from '../scim/scim-api';
import { ScimBadge } from '../scim/scim-badge';

/**
 * Groups — list (porting README #5). `GET /groups`: bare array. The number of roles comes from
 * `GET /assignments`, counted here (the contract has no counter).
 */
export function GroupsPage({ tenantId }: { tenantId: string }) {
  const { t, i18n } = useTranslation();
  const groups = useQuery(groupsQuery(tenantId));
  const assignments = useQuery(assignmentsQuery(tenantId));
  const now = new Date();
  const roles = new Map<string, number>();
  for (const row of activeRows(assignments.data)) {
    const principal = row.assignment?.principal_id;
    if (principal && row.assignment?.principal_type === 'group')
      roles.set(principal, (roles.get(principal) ?? 0) + 1);
  }

  const columns: ListColumn<ContractGroup>[] = [
    {
      id: 'name',
      header: t('access.groups.columns.name'),
      sortValue: (group) => group.name ?? '',
      cell: (group) => (
        <span className="inline-flex items-center gap-2">
          <UsersRoundIcon className="size-3.5 shrink-0 text-muted-foreground" aria-hidden />
          <span className="font-medium text-foreground">{group.name ?? group.id}</span>
          {isScimGroup(group) && <ScimBadge testId={`group-scim-${group.id ?? ''}`} />}
        </span>
      ),
    },
    {
      id: 'description',
      header: t('access.groups.columns.description'),
      cell: (group) => (
        <span className="block max-w-96 truncate text-muted-foreground">{group.description ?? '—'}</span>
      ),
    },
    {
      id: 'roles',
      header: t('access.groups.columns.roles'),
      align: 'end',
      sortValue: (group) => roles.get(group.id ?? '') ?? 0,
      cell: (group) => (
        <span className="font-mono text-xs text-muted-foreground tabular-nums">
          {assignments.data ? (roles.get(group.id ?? '') ?? 0) : '—'}
        </span>
      ),
    },
    {
      id: 'created',
      header: t('access.groups.columns.created'),
      align: 'end',
      className: 'whitespace-nowrap',
      headClassName: 'whitespace-nowrap',
      sortValue: (group) => group.created ?? '',
      cell: (group) => (
        <span className="text-muted-foreground">
          {group.created ? formatRelative(new Date(group.created), now, i18n.language) : '—'}
        </span>
      ),
    },
  ];

  return (
    <ResourceListPage<ContractGroup>
      title={t('access.groups.title')}
      description={t('access.groups.subtitle', { tenant: tenantId })}
      state={{ isPending: groups.isPending, error: groups.error, data: asPage(groups.data) }}
      columns={columns}
      rowKey={(group) => group.id ?? group.name ?? ''}
      rowHref={(group) => (group.id ? accessHref.group(tenantId, group.id) : undefined)}
      search={{
        placeholder: t('access.groups.searchPlaceholder'),
        text: (group) => `${group.name ?? ''} ${group.description ?? ''}`,
      }}
      defaultSort={{ columnId: 'name', direction: 'asc' }}
      pagination={{ mode: 'client', size: 20 }}
      primaryAction={{
        label: t('access.groups.new'),
        icon: PlusIcon,
        to: `${accessHref.groups(tenantId)}/new`,
        permission: '/group/create',
        resource: { type: 'tenant', id: tenantId },
      }}
      empty={{ title: t('access.groups.empty.title'), description: t('access.groups.empty.description') }}
      testId="groups-list"
    />
  );
}
