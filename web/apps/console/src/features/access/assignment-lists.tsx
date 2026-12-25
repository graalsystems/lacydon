// SPDX-License-Identifier: Apache-2.0
import { useQuery } from '@tanstack/react-query';
import { Link } from '@tanstack/react-router';
import { ShieldCheckIcon } from 'lucide-react';
import type { ReactNode } from 'react';
import { useTranslation } from 'react-i18next';
import type { ContractAssignmentRow } from '@/api/contract';
import { assignmentsQuery, projectsQuery } from '@/api/queries';
import { asPage, ResourceListPage, type ListColumn, type ListPrimaryAction } from '@/components/patterns';
import { PrincipalCell, principalName, ResourceCell } from '@/features/security/principals';
import { expiredRowClass, useUntilColumn } from '@/features/security/expiry';
import { RevokeButton } from '@/features/security/revoke-button';
import { formatRelative } from '@/lib/format';
import { resourceAssignmentsQuery } from './access-api';

/**
 * Two assignment views, built on `ResourceListPage` and the act 7b revocation
 * (`RevokeButton`):
 *   - `PrincipalRights`: the roles of ONE principal (user, group, token), on all
 *     resources;
 *   - `ResourceAccess`: who has access to ONE resource (a project, a secret).
 *
 * `PrincipalRights` filters `GET /assignments` in memory rather than calling `GET /users|groups|
 * identities/{id}/roles`: in the backend, `/groups/{id}/roles` answers 404 (debt 18 of
 * `backend/CLAUDE.md`), `/identities/{id}/roles` reads `principal_type = identity` while the RBAC
 * only honors `client`, and an Application has no `/roles` operation. The global list, however,
 * answers (workstream 11) and carries the composite row the revocation expects.
 */
const useSince = () => {
  const { t, i18n } = useTranslation();
  const now = new Date();
  return {
    id: 'since',
    header: t('security.assignments.columns.since'),
    align: 'end' as const,
    className: 'whitespace-nowrap',
    headClassName: 'whitespace-nowrap',
    sortValue: (row: ContractAssignmentRow) => row.assignment?.created ?? '',
    cell: (row: ContractAssignmentRow) => (
      <span className="text-muted-foreground">
        {row.assignment?.created ? formatRelative(new Date(row.assignment.created), now, i18n.language) : '—'}
      </span>
    ),
  } satisfies ListColumn<ContractAssignmentRow>;
};

function RoleCell({ tenantId, row }: { tenantId: string; row: ContractAssignmentRow }) {
  const { t } = useTranslation();
  if (!row.role?.id)
    return <span className="text-muted-foreground">{t('security.assignments.unknownRole')}</span>;
  return (
    <Link
      to="/$tenant/roles/$roleId"
      params={{ tenant: tenantId, roleId: row.role.id }}
      search={{ tab: 'summary' }}
      className="inline-flex items-center gap-1.5 text-foreground hover:underline"
    >
      <ShieldCheckIcon className="size-3.5 text-muted-foreground" aria-hidden />
      {row.role.name ?? row.role.id}
    </Link>
  );
}

export function PrincipalRights({
  tenantId,
  principalId,
  description,
  secondaryActions,
  testId = 'principal-rights',
}: {
  tenantId: string;
  principalId: string;
  description?: ReactNode;
  secondaryActions?: ReactNode;
  testId?: string;
}) {
  const { t } = useTranslation();
  const assignments = useQuery(assignmentsQuery(tenantId));
  const projects = useQuery(projectsQuery(tenantId));
  const projectNames = new Map(
    (projects.data?.items ?? []).map((project) => [project.id ?? '', project.name ?? '']),
  );
  const rows = (assignments.data ?? []).filter((row) => row.assignment?.principal_id === principalId);
  const since = useSince();
  const until = useUntilColumn();

  const columns: ListColumn<ContractAssignmentRow>[] = [
    {
      id: 'role',
      header: t('security.assignments.columns.role'),
      sortValue: (row) => row.role?.name ?? '',
      cell: (row) => <RoleCell tenantId={tenantId} row={row} />,
    },
    {
      id: 'resource',
      header: t('security.assignments.columns.resource'),
      sortValue: (row) => `${row.assignment?.resource_type ?? ''} ${row.assignment?.resource_id ?? ''}`,
      cell: (row) => <ResourceCell tenantId={tenantId} row={row} projectNames={projectNames} />,
    },
    since,
    until,
  ];

  return (
    <ResourceListPage<ContractAssignmentRow>
      title={t('access.rights.title')}
      description={description ?? t('access.rights.hint')}
      state={{
        isPending: assignments.isPending,
        error: assignments.error,
        data: asPage(assignments.isPending ? undefined : rows),
      }}
      columns={columns}
      rowKey={(row) => row.assignment?.id ?? ''}
      rowClassName={expiredRowClass}
      rowActions={(row) => (
        <RevokeButton tenantId={tenantId} row={row} testId={`revoke-${row.assignment?.id ?? ''}`} />
      )}
      defaultSort={{ columnId: 'since', direction: 'desc' }}
      pagination={{ mode: 'client', size: 20 }}
      {...(secondaryActions ? { secondaryActions } : {})}
      empty={{ title: t('access.rights.empty.title'), description: t('access.rights.empty.description') }}
      testId={testId}
    />
  );
}

export function ResourceAccess({
  tenantId,
  resource,
  title,
  description,
  primaryAction,
  secondaryActions,
  empty,
  searchPlaceholder,
  shareOn,
  testId = 'resource-access',
}: {
  tenantId: string;
  resource: { type: string; id: string };
  title: string;
  description?: ReactNode;
  primaryAction?: ListPrimaryAction;
  secondaryActions?: ReactNode;
  empty: { title: string; description?: string };
  searchPlaceholder?: string;
  /**
   * For a resource inside another one: where the caller holds `/<type>/grant`. `null` = read-only list,
   * without any action. Absent = each row is guarded on its own resource.
   */
  shareOn?: { type: string; id: string } | null;
  testId?: string;
}) {
  const { t } = useTranslation();
  const assignments = useQuery(resourceAssignmentsQuery(tenantId, resource));
  const since = useSince();
  const until = useUntilColumn();

  const columns: ListColumn<ContractAssignmentRow>[] = [
    {
      id: 'principal',
      header: t('security.assignments.columns.principal'),
      sortValue: (row) => principalName(row, ''),
      cell: (row) => <PrincipalCell row={row} />,
    },
    {
      id: 'role',
      header: t('security.assignments.columns.role'),
      sortValue: (row) => row.role?.name ?? '',
      cell: (row) => <RoleCell tenantId={tenantId} row={row} />,
    },
    since,
    until,
  ];

  return (
    <ResourceListPage<ContractAssignmentRow>
      title={title}
      {...(description === undefined ? {} : { description })}
      state={{ isPending: assignments.isPending, error: assignments.error, data: asPage(assignments.data) }}
      columns={columns}
      rowKey={(row) => row.assignment?.id ?? ''}
      rowClassName={expiredRowClass}
      {...(shareOn === null
        ? {}
        : {
            rowActions: (row: ContractAssignmentRow) => (
              <RevokeButton
                tenantId={tenantId}
                row={row}
                testId={`revoke-${row.assignment?.id ?? ''}`}
                {...(shareOn ? { permissionOn: shareOn } : {})}
              />
            ),
          })}
      search={{
        ...(searchPlaceholder ? { placeholder: searchPlaceholder } : {}),
        text: (row) => `${principalName(row, '')} ${row.principal?.email ?? ''} ${row.role?.name ?? ''}`,
      }}
      defaultSort={{ columnId: 'since', direction: 'desc' }}
      pagination={{ mode: 'client', size: 20 }}
      {...(primaryAction ? { primaryAction } : {})}
      {...(secondaryActions ? { secondaryActions } : {})}
      empty={empty}
      testId={testId}
    />
  );
}
