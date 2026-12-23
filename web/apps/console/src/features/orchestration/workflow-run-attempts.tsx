// SPDX-License-Identifier: Apache-2.0
import { useQuery } from '@tanstack/react-query';
import { Link } from '@tanstack/react-router';
import { useTranslation } from 'react-i18next';
import type { ContractWorkflowRunStep } from '@/api/contract';
import { LIVE_POLL_MS, workflowRunStepsQuery } from '@/api/queries';
import { asPage, ResourceListPage, StatusBadge, type ListColumn } from '@/components/patterns';
import { formatRelative } from '@/lib/format';
import { attemptStatus } from './orchestration-forms';
import { EntityName } from '@/features/references/entity-ref';

/**
 * The step attempts of a workflow run (`GET /workflows/{id}/runs/{runId}/steps`, 2026-10-10):
 * one row per attempt, with the job run it launched. This is the step → job run link that
 * the run events did not carry (`ChildRunLink` looked for it in `metadata`). The execution
 * state lives in the database: it survives a restart of graal-api.
 */
export function WorkflowRunAttempts({
  tenantId,
  projectId,
  workflowId,
  runId,
  live,
  subWorkflowSteps = [],
}: {
  tenantId: string;
  projectId: string;
  workflowId: string;
  runId: string;
  live: boolean;
  /** The "sub-workflow" steps: their `job_id` is a workflow and `job_run_id` the run of that one. */
  subWorkflowSteps?: string[];
}) {
  const { t, i18n } = useTranslation();
  const steps = useQuery({
    ...workflowRunStepsQuery(tenantId, workflowId, runId),
    refetchInterval: live ? LIVE_POLL_MS : false,
  });
  const now = new Date();

  const columns: ListColumn<ContractWorkflowRunStep>[] = [
    {
      id: 'step',
      header: t('orchestration.attempts.step'),
      sortValue: (row) => `${row.task_name ?? ''}#${String(row.attempt ?? 0).padStart(3, '0')}`,
      cell: (row) => <span className="font-mono text-xs">{row.task_name ?? '—'}</span>,
    },
    {
      id: 'attempt',
      header: t('orchestration.attempts.attempt'),
      align: 'end',
      sortValue: (row) => row.attempt ?? 0,
      cell: (row) => <span className="font-mono text-xs tabular-nums">#{row.attempt ?? '—'}</span>,
    },
    {
      id: 'status',
      header: t('orchestration.attempts.status'),
      sortValue: (row) => row.status ?? '',
      cell: (row) => <StatusBadge status={attemptStatus(row.status)} />,
    },
    {
      id: 'run',
      header: t('orchestration.attempts.jobRun'),
      cell: (row) =>
        row.job_id && row.job_run_id ? (
          <Link
            to={
              (subWorkflowSteps.includes(row.task_name ?? '')
                ? `/${tenantId}/projects/${projectId}/workflows/${row.job_id}/runs/${row.job_run_id}`
                : `/${tenantId}/projects/${projectId}/jobs/${row.job_id}/runs/${row.job_run_id}`) as string
            }
            className="font-mono text-xs text-primary-text underline-offset-4 hover:underline"
            aria-label={t('orchestration.attempts.openJobRun')}
          >
            <EntityName
              tenantId={tenantId}
              {...(subWorkflowSteps.includes(row.task_name ?? '')
                ? { kind: 'workflowRun' as const, scope: { projectId, workflowId: row.job_id } }
                : { kind: 'jobRun' as const, scope: { projectId, jobId: row.job_id } })}
              id={row.job_run_id}
              prefer="list"
            />
          </Link>
        ) : (
          <span className="text-muted-foreground">—</span>
        ),
    },
    {
      id: 'error',
      header: t('orchestration.attempts.error'),
      cell: (row) =>
        row.error ? (
          <span className="line-clamp-2 font-mono text-2xs text-danger-text">{row.error}</span>
        ) : (
          <span className="text-muted-foreground">—</span>
        ),
    },
    {
      // ADR 0102: where a waiting step stands (sensor, approval, lock, external status).
      id: 'progress',
      header: t('workflowEditor.run.progress'),
      cell: (row) =>
        row.progress ? (
          <span className="line-clamp-2 text-2xs text-info-text">{row.progress}</span>
        ) : (
          <span className="text-muted-foreground">—</span>
        ),
    },
    {
      id: 'started',
      header: t('orchestration.attempts.started'),
      align: 'end',
      sortValue: (row) => row.created ?? '',
      cell: (row) => (
        <span className="text-muted-foreground">
          {row.created ? formatRelative(new Date(row.created), now, i18n.language) : '—'}
        </span>
      ),
    },
  ];

  return (
    <ResourceListPage<ContractWorkflowRunStep>
      title={t('orchestration.attempts.title')}
      description={t('orchestration.attempts.description')}
      state={{ isPending: steps.isPending, error: steps.error, data: asPage(steps.data) }}
      columns={columns}
      rowKey={(row) => `${row.task_name ?? ''}#${row.attempt ?? 0}`}
      defaultSort={{ columnId: 'step', direction: 'asc' }}
      pagination={{ mode: 'client', size: 20 }}
      empty={{ title: t('orchestration.attempts.empty'), description: t('orchestration.attempts.emptyHelp') }}
      testId="workflow-run-attempts"
    />
  );
}
