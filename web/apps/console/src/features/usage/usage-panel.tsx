// SPDX-License-Identifier: Apache-2.0
import { useQueries } from '@tanstack/react-query';
import { useTranslation } from 'react-i18next';
import { classifyError, errorDetail, isFeatureDisabled, ResourceState } from '@/components/patterns';
import { MetricChart, type MetricPoint } from '@/features/runs/metric-chart';
import { getUsage, lastWindow, USAGE_METRICS, usageUrl, type UsageScope } from './usage-api';

/** Re-reading of the series: the sampling step of graal-api. */
export const USAGE_POLL_MS = 30_000;

/**
 * The CPU and memory usage of a workspace, an endpoint or a project (ADR 0053), over the
 * last hour by default. `windowMinutes` widens the window (31 days at most, `ResourceMetrics`);
 * `help` then replaces the "last hour" text. An empty series is not an error: the sampling
 * saw nothing (unit stopped, or metrics-server absent from the cluster).
 */
export function UsagePanel({
  tenantId,
  scope,
  windowMinutes = 60,
  help,
}: {
  tenantId: string;
  scope: UsageScope;
  windowMinutes?: number;
  help?: string;
}) {
  const { t, i18n } = useTranslation();
  const series = useQueries({
    queries: USAGE_METRICS.map((metric) => ({
      queryKey: ['usage', tenantId, usageUrl(scope), metric, windowMinutes],
      queryFn: ({ signal }: { signal: AbortSignal }) =>
        getUsage(scope, { metric, ...lastWindow(new Date(), windowMinutes) }, signal),
      refetchInterval: USAGE_POLL_MS,
      retry: false,
    })),
  });

  if (series.every((query) => query.isPending)) return <ResourceState kind="loading" rows={2} />;
  const failed = series.find((query) => query.error)?.error;
  if (failed && (isFeatureDisabled(failed) || series.every((query) => query.error))) {
    return <ResourceState kind={classifyError(failed)} detail={errorDetail(failed)} error={failed} />;
  }

  return (
    <div className="space-y-3" data-testid="usage-panel">
      <p className="text-2xs text-muted-foreground">{help ?? t('resourceUsage.help')}</p>
      <div className="grid gap-3 sm:grid-cols-2">
        {USAGE_METRICS.map((metric, index) => {
          const points: MetricPoint[] = (series[index]?.data ?? [])
            .filter(
              (point): point is { at: string; value: number } =>
                typeof point.at === 'string' && typeof point.value === 'number',
            )
            .sort((a, b) => a.at.localeCompare(b.at));
          return (
            <MetricChart
              key={metric}
              label={t(`resourceUsage.metrics.${metric}`)}
              points={points}
              locale={i18n.language}
            />
          );
        })}
      </div>
    </div>
  );
}
