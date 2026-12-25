// SPDX-License-Identifier: Apache-2.0
import { useQuery } from '@tanstack/react-query';
import { Link } from '@tanstack/react-router';
import { ClockIcon, FileUpIcon, ListChecksIcon, PlusIcon } from 'lucide-react';
import { useState } from 'react';
import { useTranslation } from 'react-i18next';
import type { ContractWorkflow } from '@/api/contract';
import { projectQuery, workflowsQuery } from '@/api/queries';
import { Can, ResourceListPage, type ListColumn } from '@/components/patterns';
import { Button } from '@/components/ui/button';
import { formatRelative } from '@/lib/format';
import { workflowCreateRule } from '@/features/workflows/workflow-permissions';

/**
 * Reference screen no. 3 — **a list paginated on the SERVER side**.
 * Brief: `docs/porting/wave-1/workflow-list-and-creation.md`.
 *
 * The difference with the project list, and that is the whole point of having it as a reference:
 * `GET /projects/{id}/workflows` accepts `page` and `size` (contract verified), so the screen holds the
 * current page and passes it to `ResourceListPage` in `server` mode. Search and sort, for their part,
 * stay in memory: the contract has neither `q` nor `sort`.
 */
const PAGE_SIZE = 10;

export function WorkflowsPage({ tenantId, projectId }: { tenantId: string; projectId: string }) {
  const { t, i18n } = useTranslation();
  const [page, setPage] = useState(0);
  const project = useQuery(projectQuery(tenantId, projectId));
  const workflows = useQuery(workflowsQuery(tenantId, projectId, page, PAGE_SIZE));
  const now = new Date();
  const wizardHref: string = `/${tenantId}/projects/${projectId}/workflows/new`;

  const columns: ListColumn<ContractWorkflow>[] = [
    {
      id: 'name',
      header: t('workflows.columns.name'),
      sortValue: (workflow) => workflow.name ?? '',
      cell: (workflow) => workflow.name,
    },
    {
      id: 'description',
      header: t('projects.columns.description'),
      cell: (workflow) => (
        <span className="block max-w-96 truncate text-muted-foreground">{workflow.description ?? '—'}</span>
      ),
    },
    {
      id: 'schedule',
      header: t('workflows.columns.schedule'),
      sortValue: (workflow) =>
        workflow.schedule?.type === 'cron' ? (workflow.schedule.cron_expression ?? '') : '',
      cell: (workflow) =>
        workflow.schedule?.type === 'cron' ? (
          <span className="inline-flex items-center gap-1.5 font-mono text-xs text-muted-foreground">
            <ClockIcon className="size-3" aria-hidden />
            {workflow.schedule.cron_expression}
          </span>
        ) : (
          <span className="text-muted-foreground">{t('workflows.manual')}</span>
        ),
    },
    {
      id: 'tasks',
      header: t('workflows.columns.tasks'),
      align: 'end',
      sortValue: (workflow) => workflow.tasks?.length ?? 0,
      cell: (workflow) => (
        <span className="text-muted-foreground tabular-nums">
          {t('workflows.taskCount', { count: workflow.tasks?.length ?? 0 })}
        </span>
      ),
    },
    {
      id: 'updated',
      header: t('workflows.columns.updated'),
      align: 'end',
      className: 'whitespace-nowrap',
      headClassName: 'whitespace-nowrap',
      sortValue: (workflow) => workflow.updated ?? '',
      cell: (workflow) => (
        <span className="text-muted-foreground">
          {workflow.updated ? formatRelative(new Date(workflow.updated), now, i18n.language) : '—'}
        </span>
      ),
    },
  ];

  return (
    <ResourceListPage<ContractWorkflow>
      title={t('workflows.title')}
      description={
        project.data?.name
          ? t('workflows.subtitle', { project: project.data.name })
          : t('workflows.subtitle', { context: 'unnamed' })
      }
      state={{ isPending: workflows.isPending, error: workflows.error, data: workflows.data }}
      columns={columns}
      rowKey={(workflow) => workflow.id ?? ''}
      // Added to the port of `vague-1/workflow-detail.md`: the list did not yet have a
      // target to point to, the detail screen now exists.
      rowHref={(workflow) =>
        workflow.id ? `/${tenantId}/projects/${projectId}/workflows/${workflow.id}` : undefined
      }
      search={{
        placeholder: t('workflows.searchPlaceholder'),
        text: (workflow) => `${workflow.name ?? ''} ${workflow.description ?? ''}`,
      }}
      defaultSort={{ columnId: 'name', direction: 'asc' }}
      pagination={{ mode: 'server', page, size: PAGE_SIZE, onPageChange: setPage }}
      // ADR 0102: "New workflow" opens the graph editor; the step-by-step wizard is still offered.
      primaryAction={{
        label: t('workflows.new'),
        icon: PlusIcon,
        to: `/${tenantId}/projects/${projectId}/workflows/editor`,
        ...workflowCreateRule(tenantId, projectId),
      }}
      secondaryActions={
        <>
          <Can {...workflowCreateRule(tenantId, projectId)}>
            <Button variant="outline" asChild>
              <Link to={wizardHref} data-testid="workflows-open-wizard">
                <ListChecksIcon />
                {t('workflowEditor.openWizard')}
              </Link>
            </Button>
          </Can>
          {/* ADR 0105, lot H5: import an Oozie application (writing to the project, like creating a workflow). */}
          <Can permission="/project/edit" resource={{ type: 'project', id: projectId }}>
            <Button variant="outline" asChild>
              <Link
                to="/$tenant/projects/$projectId/workflows/import-oozie"
                params={{ tenant: tenantId, projectId }}
                data-testid="workflows-import-oozie"
              >
                <FileUpIcon />
                {t('workflows.oozie.entry')}
              </Link>
            </Button>
          </Can>
        </>
      }
      empty={{ title: t('workflows.empty.title'), description: t('workflows.empty.description') }}
      testId="workflows-list"
    />
  );
}
