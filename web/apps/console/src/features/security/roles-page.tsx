// SPDX-License-Identifier: Apache-2.0
import { Link } from '@tanstack/react-router';
import { useQuery } from '@tanstack/react-query';
import { PlusIcon, ShieldCheckIcon, UsersIcon } from 'lucide-react';
import { useTranslation } from 'react-i18next';
import type { ContractRole } from '@/api/contract';
import { assignmentsQuery, rolesQuery } from '@/api/queries';
import { activeRows } from './expiry';
import { asPage, ResourceListPage, type ListColumn } from '@/components/patterns';
import { Badge } from '@/components/ui/badge';
import { Button } from '@/components/ui/button';
import { formatRelative } from '@/lib/format';

/**
 * Roles — list. Brief: `docs/porting/wave-2/security-roles.md`. **Act 7b.**
 * `GET /roles` is a bare array (49 system roles on graal-api, measured): in-memory pagination.
 * The number of holders comes from `GET /assignments`, counted here: the contract has no counter.
 */
const roleType = (role: ContractRole): 'internal' | 'custom' =>
  role.type === 'internal' ? 'internal' : 'custom';

export function RolesPage({ tenantId }: { tenantId: string }) {
  const { t, i18n } = useTranslation();
  const roles = useQuery(rolesQuery(tenantId));
  const assignments = useQuery(assignmentsQuery(tenantId));
  const now = new Date();

  const holders = new Map<string, number>();
  for (const row of activeRows(assignments.data)) {
    const roleId = row.assignment?.role_id;
    if (roleId) holders.set(roleId, (holders.get(roleId) ?? 0) + 1);
  }

  const columns: ListColumn<ContractRole>[] = [
    {
      id: 'name',
      header: t('security.roles.columns.name'),
      sortValue: (role) => role.name ?? '',
      cell: (role) => (
        <span className="inline-flex items-center gap-2">
          <ShieldCheckIcon className="size-3.5 shrink-0 text-muted-foreground" aria-hidden />
          {role.name}
        </span>
      ),
    },
    {
      id: 'type',
      header: t('security.roles.columns.type'),
      sortValue: (role) => roleType(role),
      cell: (role) => (
        <Badge variant={roleType(role) === 'internal' ? 'secondary' : 'info'}>
          {t(`security.roles.types.${roleType(role)}`)}
        </Badge>
      ),
    },
    {
      id: 'description',
      header: t('security.roles.columns.description'),
      cell: (role) => (
        <span className="block max-w-96 truncate text-muted-foreground">{role.description ?? '—'}</span>
      ),
    },
    {
      id: 'holders',
      header: t('security.roles.columns.holders'),
      align: 'end',
      sortValue: (role) => holders.get(role.id ?? '') ?? 0,
      cell: (role) => (
        <span className="font-mono text-xs text-muted-foreground tabular-nums">
          {assignments.data ? (holders.get(role.id ?? '') ?? 0) : '—'}
        </span>
      ),
    },
    {
      id: 'updated',
      header: t('security.roles.columns.updated'),
      align: 'end',
      className: 'whitespace-nowrap',
      headClassName: 'whitespace-nowrap',
      sortValue: (role) => role.updated ?? '',
      cell: (role) => (
        <span className="text-muted-foreground">
          {role.updated ? formatRelative(new Date(role.updated), now, i18n.language) : '—'}
        </span>
      ),
    },
  ];

  return (
    <ResourceListPage<ContractRole>
      title={t('security.roles.title')}
      description={t('security.roles.subtitle', { tenant: tenantId })}
      state={{ isPending: roles.isPending, error: roles.error, data: asPage(roles.data) }}
      columns={columns}
      rowKey={(role) => role.id ?? role.name ?? ''}
      rowHref={(role) => (role.id ? `/${tenantId}/roles/${role.id}` : undefined)}
      search={{
        placeholder: t('security.roles.searchPlaceholder'),
        text: (role) => `${role.name ?? ''} ${role.description ?? ''}`,
      }}
      filters={[
        {
          id: 'type',
          label: t('security.roles.columns.type'),
          options: [
            { value: 'internal', label: t('security.roles.types.internal') },
            { value: 'custom', label: t('security.roles.types.custom') },
          ],
          match: (role, value) => roleType(role) === value,
        },
      ]}
      defaultSort={{ columnId: 'name', direction: 'asc' }}
      pagination={{ mode: 'client', size: 20 }}
      primaryAction={{
        label: t('security.roles.new'),
        icon: PlusIcon,
        to: `/${tenantId}/roles/new`,
        permission: '/tenant/admin',
        resource: { type: 'tenant', id: tenantId },
      }}
      secondaryActions={
        <Button asChild variant="outline" size="sm">
          <Link
            to="/$tenant/roles/assignments"
            params={{ tenant: tenantId }}
            data-testid="roles-assignments-link"
          >
            <UsersIcon />
            {t('security.assignments.title')}
          </Link>
        </Button>
      }
      empty={{ title: t('security.roles.empty.title'), description: t('security.roles.empty.description') }}
      testId="roles-list"
    />
  );
}
