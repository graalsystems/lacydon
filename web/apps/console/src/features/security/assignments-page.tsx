// SPDX-License-Identifier: Apache-2.0
import { Link } from '@tanstack/react-router';
import { useQuery } from '@tanstack/react-query';
import { ListChecksIcon, ShieldCheckIcon } from 'lucide-react';
import { useState } from 'react';
import { useTranslation } from 'react-i18next';
import type { ContractAssignmentRow } from '@/api/contract';
import { assignmentsQuery, projectsQuery, rolePermissionsQuery } from '@/api/queries';
import {
  asPage,
  classifyError,
  ResourceListPage,
  ResourceState,
  type ListColumn,
} from '@/components/patterns';
import { Button } from '@/components/ui/button';
import { Popover, PopoverContent, PopoverTrigger } from '@/components/ui/popover';
import { formatRelative } from '@/lib/format';
import {
  asPrincipalType,
  asResourceType,
  PRINCIPAL_TYPES,
  PrincipalCell,
  principalName,
  RESOURCE_TYPES,
  ResourceCell,
} from './principals';
import { expiredRowClass, useUntilColumn } from './expiry';
import { RevokeButton } from './revoke-button';

/**
 * Role assignments. Brief: `docs/porting/wave-2/security-assignments.md`. **Act 7b**:
 * "who holds which role", and revocation. No creation form here — it is done
 * from the resource concerned, as in the legacy.
 *
 * `GET /assignments` returns composite rows `{assignment, role, principal}` (measured shape,
 * not the contract's): nothing to stitch on the screen side. The role permissions load on
 * demand, row by row, like the legacy `fetchPermissions`.
 */
export function AssignmentsPage({ tenantId }: { tenantId: string }) {
  const { t, i18n } = useTranslation();
  const assignments = useQuery(assignmentsQuery(tenantId));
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
      id: 'role',
      header: t('security.assignments.columns.role'),
      sortValue: (row) => row.role?.name ?? '',
      cell: (row) =>
        row.role?.id ? (
          <Link
            to="/$tenant/roles/$roleId"
            params={{ tenant: tenantId, roleId: row.role.id }}
            // The route validates `?tab=`: the link must carry it (otherwise `MakeRequiredSearchParams`).
            search={{ tab: 'summary' }}
            className="inline-flex items-center gap-1.5 text-foreground hover:underline"
          >
            <ShieldCheckIcon className="size-3.5 text-muted-foreground" aria-hidden />
            {row.role.name ?? row.role.id}
          </Link>
        ) : (
          <span className="text-muted-foreground">{t('security.assignments.unknownRole')}</span>
        ),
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
      headClassName: 'whitespace-nowrap',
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
      title={t('security.assignments.title')}
      description={t('security.assignments.subtitle')}
      state={{ isPending: assignments.isPending, error: assignments.error, data: asPage(assignments.data) }}
      columns={columns}
      rowKey={(row) => row.assignment?.id ?? ''}
      rowClassName={expiredRowClass}
      rowActions={(row) => (
        <span className="inline-flex items-center justify-end gap-1">
          {row.role?.id && <PermissionsPopover tenantId={tenantId} roleId={row.role.id} />}
          <RevokeButton tenantId={tenantId} row={row} testId={`revoke-${row.assignment?.id ?? ''}`} />
        </span>
      )}
      search={{
        placeholder: t('security.assignments.searchPlaceholder'),
        text: (row) =>
          `${principalName(row, '')} ${row.principal?.email ?? ''} ${row.role?.name ?? ''} ${row.assignment?.resource_id ?? ''} ${projectNames.get(row.assignment?.resource_id ?? '') ?? ''}`,
      }}
      filters={[
        {
          id: 'principalType',
          label: t('security.assignments.filters.principalType'),
          options: PRINCIPAL_TYPES.map((type) => ({
            value: type,
            label: t(`security.assignments.principalTypes.${type}`),
          })),
          match: (row, value) => asPrincipalType(row.assignment?.principal_type) === value,
        },
        {
          id: 'resourceType',
          label: t('security.assignments.filters.resourceType'),
          options: RESOURCE_TYPES.map((type) => ({
            value: type,
            label: t(`security.assignments.resourceTypes.${type}`),
          })),
          match: (row, value) => asResourceType(row.assignment?.resource_type) === value,
        },
      ]}
      defaultSort={{ columnId: 'since', direction: 'desc' }}
      pagination={{ mode: 'client', size: 20 }}
      secondaryActions={
        <Button asChild variant="outline" size="sm">
          <Link to="/$tenant/roles" params={{ tenant: tenantId }} data-testid="assignments-roles-link">
            <ShieldCheckIcon />
            {t('security.roles.title')}
          </Link>
        </Button>
      }
      empty={{
        title: t('security.assignments.empty.title'),
        description: t('security.assignments.empty.description'),
      }}
      testId="assignments-list"
    />
  );
}

/** Permissions of a row's role, loaded only when asked (one request per role, cached). */
function PermissionsPopover({ tenantId, roleId }: { tenantId: string; roleId: string }) {
  const { t } = useTranslation();
  const [open, setOpen] = useState(false);
  const permissions = useQuery({ ...rolePermissionsQuery(tenantId, roleId), enabled: open });
  return (
    <Popover open={open} onOpenChange={setOpen}>
      <PopoverTrigger asChild>
        <Button
          variant="ghost"
          size="icon-sm"
          aria-label={t('security.assignments.showPermissions')}
          data-testid={`assignment-permissions-${roleId}`}
        >
          <ListChecksIcon />
        </Button>
      </PopoverTrigger>
      <PopoverContent align="end" className="w-72 space-y-2">
        <p className="text-xs font-medium text-foreground">{t('security.assignments.permissionsOf')}</p>
        {permissions.isPending ? (
          <ResourceState kind="loading" rows={2} />
        ) : permissions.error ? (
          <ResourceState kind={classifyError(permissions.error)} />
        ) : (permissions.data ?? []).length === 0 ? (
          <p className="text-2xs text-muted-foreground">{t('security.roles.detail.noPermissions')}</p>
        ) : (
          <ul className="flex flex-wrap gap-1" data-testid="assignment-permissions">
            {(permissions.data ?? []).map((permission) => (
              <li
                key={permission}
                className="rounded-md bg-surface-2 px-1.5 py-0.5 font-mono text-2xs text-foreground"
              >
                {permission}
              </li>
            ))}
          </ul>
        )}
      </PopoverContent>
    </Popover>
  );
}
