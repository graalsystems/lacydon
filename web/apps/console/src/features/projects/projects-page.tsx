// SPDX-License-Identifier: Apache-2.0
import { useQuery } from '@tanstack/react-query';
import { PlusIcon } from 'lucide-react';
import { useTranslation } from 'react-i18next';
import type { ContractProject } from '@/api/contract';
import { projectsQuery } from '@/api/queries';
import { ResourceListPage, type ListColumn } from '@/components/patterns';
import { formatRelative } from '@/lib/format';
import { cn } from '@/lib/utils';
import { PROJECT_BADGES, projectBadgeTone } from './badges';
import { EntityRef } from '@/features/references/entity-ref';

/**
 * Reference screen no. 1 — **a list**. Brief: `docs/porting/wave-1/project-list.md`.
 *
 * The whole screen is configuration of `ResourceListPage`: no `<Table>`, skeleton, error message
 * or pagination footer written here. This is exactly what a porting agent must
 * reproduce for the 30 other lists in scope.
 *
 * `GET /projects` returns a **bare array** (no `page`/`size` parameter in the contract): pagination
 * is therefore in memory. `projectsQuery` already normalizes the response through `toPage`.
 */
export function ProjectsPage({ tenantId }: { tenantId: string }) {
  const { t, i18n } = useTranslation();
  const projects = useQuery(projectsQuery(tenantId));
  const now = new Date();

  const columns: ListColumn<ContractProject>[] = [
    {
      id: 'name',
      header: t('projects.columns.name'),
      sortValue: (project) => project.name ?? '',
      cell: (project) => (
        <span className="inline-flex items-center gap-2">
          <span className={cn('size-2 shrink-0 rounded-full', projectBadgeTone(project.badge))} aria-hidden />
          {project.name}
        </span>
      ),
    },
    {
      id: 'description',
      header: t('projects.columns.description'),
      // Truncation goes on an inner block: a `<td>` honors `max-w` only with `table-fixed`,
      // otherwise the column widens the table and the last column goes out of the frame.
      cell: (project) => (
        <span className="block max-w-96 truncate text-muted-foreground">{project.description ?? '—'}</span>
      ),
    },
    {
      id: 'labels',
      header: t('projects.columns.labels'),
      cell: (project) => {
        const labels = Object.entries(project.labels ?? {});
        return (
          <span className="flex max-w-64 items-center gap-1 overflow-hidden">
            {labels.slice(0, 2).map(([key, value]) => (
              <span
                key={key}
                className="shrink-0 rounded-md bg-surface-2 px-1.5 py-0.5 font-mono text-2xs text-muted-foreground"
              >
                {key}={value}
              </span>
            ))}
            {labels.length > 2 && (
              <span className="text-2xs text-subtle-foreground">+{labels.length - 2}</span>
            )}
          </span>
        );
      },
    },
    {
      id: 'owner',
      header: t('projects.columns.owner'),
      className: 'whitespace-nowrap',
      sortValue: (project) => project.owner ?? '',
      cell: (project) => <EntityRef tenantId={tenantId} kind="principal" id={project.owner} />,
    },
    {
      id: 'updated',
      header: t('projects.columns.updated'),
      align: 'end',
      className: 'whitespace-nowrap',
      headClassName: 'whitespace-nowrap',
      sortValue: (project) => project.updated ?? '',
      cell: (project) => (
        <span className="text-muted-foreground">
          {project.updated ? formatRelative(new Date(project.updated), now, i18n.language) : '—'}
        </span>
      ),
    },
  ];

  return (
    <ResourceListPage<ContractProject>
      title={t('projects.title')}
      description={t('projects.subtitle', { tenant: tenantId })}
      state={{ isPending: projects.isPending, error: projects.error, data: projects.data }}
      columns={columns}
      rowKey={(project) => project.id ?? project.name ?? ''}
      rowHref={(project) => (project.id ? `/${tenantId}/projects/${project.id}` : undefined)}
      search={{
        placeholder: t('projects.searchPlaceholder'),
        text: (project) => `${project.name ?? ''} ${project.description ?? ''}`,
      }}
      filters={[
        {
          id: 'badge',
          label: t('projects.columns.badge'),
          options: PROJECT_BADGES.map((badge) => ({ value: badge.value, label: t(badge.labelKey) })),
          match: (project, value) => (project.badge ?? 'neutral') === value,
        },
      ]}
      defaultSort={{ columnId: 'name', direction: 'asc' }}
      pagination={{ mode: 'client', size: 10 }}
      primaryAction={{
        label: t('projects.new'),
        icon: PlusIcon,
        to: `/${tenantId}/projects/new`,
        permission: '/project/create',
        resource: { type: 'tenant', id: tenantId },
      }}
      empty={{ title: t('projects.empty.title'), description: t('projects.empty.description') }}
      testId="projects-list"
    />
  );
}
