// SPDX-License-Identifier: Apache-2.0
import { useQuery } from '@tanstack/react-query';
import { useTranslation } from 'react-i18next';
import { projectQuery } from '@/api/queries';
import { Can, PageHeader, ResourceState } from '@/components/patterns';
import { ToggleGroup, ToggleGroupItem } from '@/components/ui/toggle-group';
import { UsagePanel } from '@/features/usage/usage-panel';
import { asMetricWindow, METRIC_WINDOWS, type MetricWindow } from './metric-window';

/**
 * Métriques d'un projet (porting README #28, legacy `project/metrics` — un écran VIDE dans
 * l'ancienne console, sans aucun appel). Ici les séries CPU et mémoire de
 * `GET /projects/{id}/metrics?metric=cpu|memory&from&to` (`getMetricsForProject`, ADR 0053) : la
 * somme des pods portant le label du projet, c'est-à-dire ses runs. Lecture gardée par le droit de
 * lire le projet, comme au backend (`ProjectManager#findProjectById`).
 */
export function ProjectMetricsPage({
  tenantId,
  projectId,
  period,
  onPeriodChange,
}: {
  tenantId: string;
  projectId: string;
  period: MetricWindow;
  onPeriodChange: (period: MetricWindow) => void;
}) {
  const { t } = useTranslation();
  const project = useQuery(projectQuery(tenantId, projectId));
  const name = project.data?.name ?? projectId;

  return (
    <div className="mx-auto max-w-5xl space-y-5 px-6 py-5" data-testid="project-metrics">
      <PageHeader
        title={t('projectMetrics.title')}
        description={t('projectMetrics.subtitle', { project: name })}
        actions={
          <ToggleGroup
            type="single"
            variant="outline"
            size="sm"
            value={period}
            onValueChange={(next: string) => {
              if (next) onPeriodChange(asMetricWindow(next));
            }}
            aria-label={t('projectMetrics.window')}
            data-testid="project-metrics-window"
          >
            {(Object.keys(METRIC_WINDOWS) as MetricWindow[]).map((key) => (
              <ToggleGroupItem key={key} value={key} data-testid={`project-metrics-window-${key}`}>
                {t(`projectMetrics.windows.${key}`)}
              </ToggleGroupItem>
            ))}
          </ToggleGroup>
        }
      />
      <Can permission="/project/read" resource={{ type: 'project', id: projectId }}>
        {(verdict) =>
          verdict.pending ? (
            <ResourceState kind="loading" rows={2} />
          ) : verdict.allowed ? (
            <UsagePanel
              tenantId={tenantId}
              scope={{ kind: 'project', projectId }}
              windowMinutes={METRIC_WINDOWS[period]}
              help={t('projectMetrics.help')}
            />
          ) : (
            <ResourceState kind="forbidden" />
          )
        }
      </Can>
    </div>
  );
}
