// SPDX-License-Identifier: Apache-2.0
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import { useNavigate } from '@tanstack/react-router';
import { Trash2Icon } from 'lucide-react';
import { useState, type ReactNode } from 'react';
import { useTranslation } from 'react-i18next';
import { toast } from 'sonner';
import { deleteRole, type ContractAssignmentRow, type ContractRole } from '@/api/contract';
import { assignmentsQuery, projectsQuery, queryKeys, rolePermissionsQuery, roleQuery } from '@/api/queries';
import {
  asPage,
  Can,
  classifyError,
  errorDetail,
  ResourceDetailPage,
  ResourceListPage,
  ResourceState,
  type DetailTab,
  type ListColumn,
} from '@/components/patterns';
import { Badge } from '@/components/ui/badge';
import { Button } from '@/components/ui/button';
import { formatRelative } from '@/lib/format';
import { ConfirmDialog } from './confirm-dialog';
import { PrincipalCell, principalName, ResourceCell } from './principals';
import { RevokeButton } from './revoke-button';
import { activeRows, expiredRowClass, useUntilColumn } from './expiry';
import type { RoleTab } from './role-tabs';
import { isRoleTab } from './role-tabs';

/**
 * Role — detail. Brief: `docs/porting/wave-2/security-roles.md`. **Act 7b**: it shows the
 * role held by `agent-mcp`, then revokes it live (Holders tab).
 *
 * The legacy had only one tab; "who holds this role" lived in the Assignments screen. Here
 * the holders are a tab of the role: `GET /assignments` does not filter by role in the contract
 * (`resource_type`/`resource_id` only), so the filter is in memory.
 */
export function RoleDetailPage({
  tenantId,
  roleId,
  tab,
  onTabChange,
}: {
  tenantId: string;
  roleId: string;
  tab: RoleTab;
  onTabChange: (tab: RoleTab) => void;
}) {
  const { t } = useTranslation();
  const navigate = useNavigate();
  const queryClient = useQueryClient();
  const role = useQuery(roleQuery(tenantId, roleId));
  const assignments = useQuery(assignmentsQuery(tenantId));
  const holders = (assignments.data ?? []).filter((row) => row.assignment?.role_id === roleId);
  const activeHolders = activeRows(holders).length;
  const [confirm, setConfirm] = useState(false);
  const type: 'internal' | 'custom' = role.data?.type === 'internal' ? 'internal' : 'custom';

  const remove = useMutation({
    mutationFn: () => deleteRole(roleId),
    onSuccess: async () => {
      toast.success(t('security.roles.deleted', { name: role.data?.name ?? roleId }));
      await Promise.all([
        queryClient.invalidateQueries({ queryKey: queryKeys.roles(tenantId) }),
        queryClient.invalidateQueries({ queryKey: queryKeys.assignments(tenantId) }),
      ]);
      await navigate({ to: `/${tenantId}/roles`, replace: true });
    },
    onError: (error) =>
      toast.error(
        t('security.roles.deleteFailed', {
          detail: errorDetail(error) ?? t('security.common.unknownDetail'),
        }),
      ),
  });

  const tabs: DetailTab[] = [
    {
      id: 'summary',
      label: t('security.roles.detail.tabs.summary'),
      content: () => <SummaryTab tenantId={tenantId} roleId={roleId} role={role.data} type={type} />,
    },
    {
      id: 'holders',
      label: t('security.roles.detail.tabs.holders'),
      badge: assignments.data ? <Badge variant="secondary">{activeHolders}</Badge> : undefined,
      content: () => (
        <HoldersTab
          tenantId={tenantId}
          holders={holders}
          isPending={assignments.isPending}
          error={assignments.error}
        />
      ),
    },
  ];

  return (
    <>
      <ResourceDetailPage
        title={role.data?.name ?? roleId}
        description={t('security.roles.detail.subtitle', {
          type: t(`security.roles.types.${type}`),
          count: activeHolders,
        })}
        backTo={`/${tenantId}/roles`}
        state={{
          isPending: role.isPending,
          error: role.error,
          found: !role.isSuccess || Boolean(role.data?.id),
        }}
        tabs={tabs}
        activeTab={tab}
        onTabChange={(next) => onTabChange(isRoleTab(next) ? next : 'summary')}
        actions={
          // A system role cannot be deleted: the action does not exist for it.
          type === 'custom' ? (
            <Can permission="/role/delete" resource={{ type: 'tenant', id: tenantId }} mode="disable">
              <Button
                variant="outline"
                className="text-danger-text"
                onClick={() => setConfirm(true)}
                data-testid="role-delete"
              >
                <Trash2Icon />
                {t('security.roles.delete')}
              </Button>
            </Can>
          ) : undefined
        }
        testId="role-detail"
      />
      <ConfirmDialog
        open={confirm}
        onOpenChange={setConfirm}
        title={t('security.roles.delete')}
        description={t('security.roles.confirmDelete', { name: role.data?.name ?? roleId })}
        confirmLabel={t('security.roles.delete')}
        pending={remove.isPending}
        onConfirm={() => remove.mutate(undefined, { onSettled: () => setConfirm(false) })}
        testId="role-delete-dialog"
      />
    </>
  );
}

function SummaryTab({
  tenantId,
  roleId,
  role,
  type,
}: {
  tenantId: string;
  roleId: string;
  role: ContractRole | undefined;
  type: 'internal' | 'custom';
}) {
  const { t, i18n } = useTranslation();
  const permissions = useQuery(rolePermissionsQuery(tenantId, roleId));
  const now = new Date();

  return (
    <div className="space-y-8">
      <dl className="grid gap-x-8 gap-y-3 text-control sm:grid-cols-2">
        <Row label={t('security.roles.detail.identifier')}>
          <span className="font-mono text-xs text-muted-foreground">{role?.id ?? roleId}</span>
        </Row>
        <Row label={t('security.roles.columns.type')}>
          <Badge variant={type === 'internal' ? 'secondary' : 'info'}>
            {t(`security.roles.types.${type}`)}
          </Badge>
        </Row>
        <Row label={t('security.roles.columns.description')}>
          <span className="text-muted-foreground">{role?.description ?? '—'}</span>
        </Row>
        <Row label={t('security.roles.detail.created')}>
          <span className="text-muted-foreground">
            {role?.created ? formatRelative(new Date(role.created), now, i18n.language) : '—'}
          </span>
        </Row>
      </dl>

      <section className="space-y-3" data-testid="role-permissions">
        <div>
          <h3 className="text-sm font-medium text-foreground">{t('security.roles.detail.permissions')}</h3>
          <p className="text-2xs text-muted-foreground">{t('security.roles.detail.permissionsHint')}</p>
        </div>
        {permissions.isPending ? (
          <ResourceState kind="loading" rows={2} />
        ) : permissions.error ? (
          <ResourceState kind={classifyError(permissions.error)} />
        ) : (permissions.data ?? []).length === 0 ? (
          <ResourceState kind="empty" description={t('security.roles.detail.noPermissions')} />
        ) : (
          <ul className="flex flex-wrap gap-1.5">
            {(permissions.data ?? []).map((permission) => (
              <li
                key={permission}
                className="rounded-md bg-surface-2 px-2 py-0.5 font-mono text-xs text-foreground"
                data-permission={permission}
              >
                {permission}
              </li>
            ))}
          </ul>
        )}
      </section>
    </div>
  );
}

function HoldersTab({
  tenantId,
  holders,
  isPending,
  error,
}: {
  tenantId: string;
  holders: ContractAssignmentRow[];
  isPending: boolean;
  error: unknown;
}) {
  const { t, i18n } = useTranslation();
  const projects = useQuery(projectsQuery(tenantId));
  const projectNames = new Map(
    (projects.data?.items ?? []).map((project) => [project.id ?? '', project.name ?? '']),
  );
  const now = new Date();
  const until = useUntilColumn();

  const columns: ListColumn<ContractAssignmentRow>[] = [
    {
      id: 'principal',
      header: t('security.assignments.columns.principal'),
      sortValue: (row) => principalName(row, ''),
      cell: (row) => <PrincipalCell row={row} />,
    },
    {
      id: 'resource',
      header: t('security.assignments.columns.resource'),
      sortValue: (row) => `${row.assignment?.resource_type ?? ''} ${row.assignment?.resource_id ?? ''}`,
      cell: (row) => <ResourceCell tenantId={tenantId} row={row} projectNames={projectNames} />,
    },
    {
      id: 'since',
      header: t('security.assignments.columns.since'),
      align: 'end',
      className: 'whitespace-nowrap',
      sortValue: (row) => row.assignment?.created ?? '',
      cell: (row) => (
        <span className="text-muted-foreground">
          {row.assignment?.created
            ? formatRelative(new Date(row.assignment.created), now, i18n.language)
            : '—'}
        </span>
      ),
    },
    until,
  ];

  return (
    <ResourceListPage<ContractAssignmentRow>
      title={t('security.roles.detail.tabs.holders')}
      description={t('security.roles.detail.holdersHint')}
      state={{ isPending, error, data: asPage(isPending ? undefined : holders) }}
      columns={columns}
      rowKey={(row) => row.assignment?.id ?? ''}
      rowClassName={expiredRowClass}
      rowActions={(row) => (
        <RevokeButton tenantId={tenantId} row={row} testId={`revoke-${row.assignment?.id ?? ''}`} />
      )}
      defaultSort={{ columnId: 'since', direction: 'desc' }}
      pagination={{ mode: 'client', size: 20 }}
      empty={{ title: t('security.assignments.empty.title') }}
      testId="role-holders"
    />
  );
}

function Row({ label, children }: { label: string; children: ReactNode }) {
  return (
    <div className="flex items-baseline justify-between gap-4 border-b pb-2">
      <dt className="text-muted-foreground">{label}</dt>
      <dd className="text-right text-foreground">{children}</dd>
    </div>
  );
}
