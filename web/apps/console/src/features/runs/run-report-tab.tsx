// SPDX-License-Identifier: Apache-2.0
import { useQuery } from '@tanstack/react-query';
import {
  CheckIcon,
  CircleDashedIcon,
  MinusIcon,
  ScrollTextIcon,
  TriangleAlertIcon,
  XIcon,
  type LucideIcon,
} from 'lucide-react';
import { useTranslation } from 'react-i18next';
import {
  asPage,
  classifyError,
  errorDetail,
  ResourceListPage,
  ResourceState,
  type ListColumn,
} from '@/components/patterns';
import { Badge } from '@/components/ui/badge';
import { Button } from '@/components/ui/button';
import { formatDuration } from '@/lib/format';
import {
  asRunOutcome,
  countOutcomes,
  orderSteps,
  RUN_OUTCOMES,
  runReportQuery,
  type RunOutcome,
  type RunReportStep,
} from './run-report-api';

/**
 * Issue normalisée d'une étape. Pas `StatusBadge` : le pattern (gelé) ne connaît que les états d'un
 * RUN. Même grille de teintes (`STATUS_TONES`) et une icône par issue : la couleur n'est jamais seule.
 */
const TONES: Record<
  RunOutcome,
  { variant: 'success' | 'warning' | 'destructive' | 'secondary'; icon: LucideIcon }
> = {
  success: { variant: 'success', icon: CheckIcon },
  warning: { variant: 'warning', icon: TriangleAlertIcon },
  failure: { variant: 'destructive', icon: XIcon },
  skipped: { variant: 'secondary', icon: MinusIcon },
  unknown: { variant: 'secondary', icon: CircleDashedIcon },
};

export function OutcomeBadge({ outcome }: { outcome: string | undefined }) {
  const { t } = useTranslation();
  const known = asRunOutcome(outcome);
  const { variant, icon: Icon } = TONES[known];
  return (
    <Badge variant={variant} data-outcome={known}>
      <Icon strokeWidth={2.5} aria-hidden />
      {t(`run.report.outcomes.${known}`)}
    </Badge>
  );
}

const show = (value: string | number | undefined) =>
  value === undefined || value === '' ? '—' : String(value);

/**
 * Onglet « Rapport » d'un run (lot L4) : `GET …/report`, ce que le run a DÉCLARÉ, étape par étape,
 * quel que soit son outil (le producteur n'est qu'un libellé). Étapes en échec d'abord. Un run sans
 * rapport (`available: false`) : l'état vide, qui dit comment en émettre un.
 */
export function RunReportTab({
  tenantId,
  jobId,
  runId,
  failed = false,
  onShowLogs,
}: {
  tenantId: string;
  jobId: string;
  runId: string;
  /** Run en échec : l'état vide renvoie aux Logs, où est la cause (retour de Vincent, 2026-11-06). */
  failed?: boolean;
  onShowLogs?: () => void;
}) {
  const { t, i18n } = useTranslation();
  const report = useQuery(runReportQuery(tenantId, jobId, runId));
  const steps = orderSteps(report.data?.steps ?? []);
  const counts = countOutcomes(steps);
  const invocations = report.data?.invocations ?? [];
  const truncated = invocations.some((invocation) => invocation.truncated);

  const columns: ListColumn<RunReportStep>[] = [
    {
      id: 'outcome',
      header: t('run.report.columns.outcome'),
      cell: (step) => <OutcomeBadge outcome={step.outcome} />,
    },
    {
      id: 'name',
      header: t('run.report.columns.step'),
      cell: (step) => (
        <span className="flex flex-col">
          <span className="font-mono text-xs">{step.name ?? step.id ?? '—'}</span>
          {step.name && step.id && step.name !== step.id && (
            <span className="font-mono text-2xs text-muted-foreground">{step.id}</span>
          )}
        </span>
      ),
    },
    {
      id: 'kind',
      header: t('run.report.columns.kind'),
      cell: (step) => <span className="text-muted-foreground">{show(step.kind)}</span>,
    },
    {
      id: 'invocation',
      header: t('run.report.columns.invocation'),
      cell: (step) => (
        <span className="font-mono text-2xs text-muted-foreground">{show(step.invocation)}</span>
      ),
    },
    {
      id: 'duration',
      header: t('run.report.columns.duration'),
      cell: (step) => (
        <span className="font-mono text-xs tabular-nums">
          {step.duration_seconds === undefined ? '—' : formatDuration(step.duration_seconds, i18n.language)}
        </span>
      ),
    },
    {
      id: 'rows',
      header: t('run.report.columns.rows'),
      cell: (step) => <span className="font-mono text-xs tabular-nums">{show(step.rows_affected)}</span>,
    },
    {
      id: 'failures',
      header: t('run.report.columns.failures'),
      cell: (step) => <span className="font-mono text-xs tabular-nums">{show(step.failures)}</span>,
    },
    {
      id: 'message',
      header: t('run.report.columns.message'),
      cell: (step) => <span className="text-muted-foreground">{step.message ?? '—'}</span>,
    },
  ];

  if (report.isPending) return <ResourceState kind="loading" rows={4} />;
  if (report.error)
    return <ResourceState kind={classifyError(report.error)} detail={errorDetail(report.error)} />;
  if (!report.data?.available)
    return (
      <ResourceState
        kind="empty"
        title={t('run.report.empty.title')}
        description={failed ? t('run.report.empty.failedDescription') : t('run.report.empty.description')}
        action={
          failed && onShowLogs ? (
            <Button variant="outline" size="sm" onClick={onShowLogs} data-testid="run-report-show-logs">
              <ScrollTextIcon aria-hidden />
              {t('run.report.empty.showLogs')}
            </Button>
          ) : undefined
        }
      />
    );
  return (
    <div data-testid="run-report">
      <ResourceListPage<RunReportStep>
        title={t('run.report.title')}
        description={
          invocations.length
            ? t('run.report.invocations', {
                list: invocations
                  .map((invocation) =>
                    t('run.report.invocation', {
                      command: invocation.command ?? '—',
                      code: invocation.exit_code ?? '—',
                    }),
                  )
                  .join(' · '),
              })
            : undefined
        }
        meta={
          <span
            className="inline-flex flex-wrap items-center gap-2 text-2xs text-muted-foreground"
            data-testid="run-report-summary"
          >
            {report.data.producer && (
              <Badge variant="outline">{t('run.report.producer', { producer: report.data.producer })}</Badge>
            )}
            {RUN_OUTCOMES.filter((outcome) => counts[outcome] > 0).map((outcome) => (
              <span key={outcome} className="inline-flex items-center gap-1">
                <OutcomeBadge outcome={outcome} />
                <span className="tabular-nums">{counts[outcome]}</span>
              </span>
            ))}
            {truncated && <span>{t('run.report.truncated')}</span>}
          </span>
        }
        state={{ isPending: false, data: asPage(steps) }}
        columns={columns}
        rowKey={(step) => `${step.invocation ?? ''}|${step.id ?? ''}`}
        search={{
          placeholder: t('run.report.search'),
          text: (step) => `${step.name ?? ''} ${step.id ?? ''} ${step.kind ?? ''}`,
        }}
        filters={[
          {
            id: 'outcome',
            label: t('run.report.columns.outcome'),
            options: RUN_OUTCOMES.filter((outcome) => counts[outcome] > 0).map((outcome) => ({
              value: outcome,
              label: t(`run.report.outcomes.${outcome}`),
            })),
            match: (step, value) => asRunOutcome(step.outcome) === value,
          },
        ]}
        pagination={{ mode: 'client', size: 50 }}
        empty={{ title: t('run.report.noSteps') }}
        testId="run-report-steps"
      />
    </div>
  );
}
