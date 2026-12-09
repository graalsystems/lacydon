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
 * Les tentatives d'étape d'un run de workflow (`GET /workflows/{id}/runs/{runId}/steps`, 2026-10-10) :
 * une ligne par tentative, avec le run de job qu'elle a lancé. C'est le lien étape → run de job que
 * les événements du run ne portaient pas (`ChildRunLink` le cherchait dans `metadata`). L'état
 * d'exécution vit en base : il survit à un redémarrage de graal-api.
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
  /** Les étapes « sous-workflow » : leur `job_id` est un workflow et `job_run_id` le run de celui-ci. */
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
      // ADR 0102 : où en est une étape qui attend (capteur, approbation, verrou, statut externe).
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
