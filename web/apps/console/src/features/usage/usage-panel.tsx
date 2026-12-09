// SPDX-License-Identifier: Apache-2.0
import { useQueries } from '@tanstack/react-query';
import { useTranslation } from 'react-i18next';
import { classifyError, errorDetail, isFeatureDisabled, ResourceState } from '@/components/patterns';
import { MetricChart, type MetricPoint } from '@/features/runs/metric-chart';
import { getUsage, lastWindow, USAGE_METRICS, usageUrl, type UsageScope } from './usage-api';

/** Relecture des séries : le pas de relevé de graal-api. */
export const USAGE_POLL_MS = 30_000;

/**
 * L'usage CPU et mémoire d'un espace de travail, d'un endpoint ou d'un projet (ADR 0053), sur la
 * dernière heure par défaut. `windowMinutes` élargit la fenêtre (31 jours au plus, `ResourceMetrics`) ;
 * `help` remplace alors le texte « dernière heure ». Une série vide n'est pas une erreur : le relevé
 * n'a rien vu (unité arrêtée, ou metrics-server absent du cluster).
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
