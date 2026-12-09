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
import { RevokeButton } from '@/features/security/revoke-button';
import { formatRelative } from '@/lib/format';
import { resourceAssignmentsQuery } from './access-api';

/**
 * Deux vues d'affectations, bâties sur `ResourceListPage` et la révocation de l'acte 7b
 * (`RevokeButton`) :
 *   - `PrincipalRights` : les rôles d'UN principal (utilisateur, groupe, jeton), sur toutes les
 *     ressources ;
 *   - `ResourceAccess` : qui a accès à UNE ressource (un projet, un secret).
 *
 * `PrincipalRights` filtre en mémoire `GET /assignments` plutôt que d'appeler `GET /users|groups|
 * identities/{id}/roles` : au backend, `/groups/{id}/roles` répond 404 (dette 18 de
 * `backend/CLAUDE.md`), `/identities/{id}/roles` lit `principal_type = identity` alors que le RBAC
 * n'honore que `client`, et une Application n'a pas d'opération `/roles`. La liste globale, elle,
 * répond (chantier 11) et porte la ligne composite qu'attend la révocation.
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
  testId?: string;
}) {
  const { t } = useTranslation();
  const assignments = useQuery(resourceAssignmentsQuery(tenantId, resource));
  const since = useSince();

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
  ];

  return (
    <ResourceListPage<ContractAssignmentRow>
      title={title}
      {...(description === undefined ? {} : { description })}
      state={{ isPending: assignments.isPending, error: assignments.error, data: asPage(assignments.data) }}
      columns={columns}
      rowKey={(row) => row.assignment?.id ?? ''}
      rowActions={(row) => (
        <RevokeButton tenantId={tenantId} row={row} testId={`revoke-${row.assignment?.id ?? ''}`} />
      )}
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
