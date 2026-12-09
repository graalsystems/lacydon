// SPDX-License-Identifier: Apache-2.0
import { useQuery } from '@tanstack/react-query';
import type { TFunction } from 'i18next';
import { CpuIcon, GaugeIcon, ReceiptTextIcon, TriangleAlertIcon } from 'lucide-react';
import type { ReactNode } from 'react';
import { useTranslation } from 'react-i18next';
import { classifyError, errorDetail, PageHeader, ResourceState } from '@/components/patterns';
import { cn } from '@/lib/utils';
import { UsageMeter } from '../shared/usage-meter';
import { useRange } from '../usage/use-range';
import { PeriodSelect } from '../usage/usage-page';
import type { UsagePeriod } from '../usage/usage-model';
import { subscriptionUsageQuery, type VcpuQuotaStatus } from './subscription-api';
import { formatVcpu, subscriptionView, type SubscriptionView } from './subscription-model';

/** Pourquoi le quota est inconnu, dit à l'administrateur (avec le geste qui le rendrait lisible). */
function quotaReason(t: TFunction, status: VcpuQuotaStatus, namespace: string | null): string {
  const ns = namespace ?? 'graal-run';
  switch (status) {
    case 'forbidden':
      return t('admin.subscription.quota.forbidden', { namespace: ns });
    case 'absent':
      return t('admin.subscription.quota.absent', { namespace: ns });
    case 'no_infrastructure':
      return t('admin.subscription.quota.noInfrastructure', { namespace: ns });
    case 'unavailable':
      return t('admin.subscription.quota.unavailable');
    default:
      return t('admin.subscription.quota.error', { namespace: ns });
  }
}

/** Un indicateur : libellé, valeur (ou « inconnu » et sa raison), complément. Skill `dataviz` : stat tile. */
function Indicator({
  icon: Icon,
  label,
  value,
  unknown,
  children,
  testId,
}: {
  icon: typeof CpuIcon;
  label: string;
  value: string | null;
  unknown: string;
  children?: ReactNode;
  testId: string;
}) {
  const { t } = useTranslation();
  return (
    <section
      className="flex min-w-0 flex-col gap-3 rounded-xl border bg-surface-1 p-4"
      data-testid={testId}
      data-known={value === null ? 'false' : 'true'}
    >
      <p className="flex items-center gap-2 text-caption text-muted-foreground uppercase">
        <Icon className="size-3.5" aria-hidden />
        {label}
      </p>
      {value === null ? (
        <div className="space-y-1">
          <p className="text-lg font-semibold text-muted-foreground">{t('admin.subscription.unknown')}</p>
          <p className="text-2xs text-muted-foreground">{unknown}</p>
        </div>
      ) : (
        <p className="text-2xl font-semibold text-foreground tabular-nums">
          {value}{' '}
          <span className="text-sm font-normal text-muted-foreground">{t('admin.subscription.vcpu')}</span>
        </p>
      )}
      {children}
    </section>
  );
}

function Indicators({ view }: { view: SubscriptionView }) {
  const { t, i18n } = useTranslation();
  const vcpu = (value: number | null) => (value === null ? null : formatVcpu(value, i18n.language));
  const peakAt = view.peakAt ? new Date(view.peakAt) : null;
  return (
    <div className="grid gap-3 md:grid-cols-3">
      <Indicator
        icon={ReceiptTextIcon}
        label={t('admin.subscription.subscribed.label')}
        value={vcpu(view.subscribed)}
        unknown={t('admin.subscription.subscribed.unknown')}
        testId="subscription-subscribed"
      >
        <p className="text-2xs text-muted-foreground">{t('admin.subscription.subscribed.hint')}</p>
      </Indicator>
      <Indicator
        icon={GaugeIcon}
        label={t('admin.subscription.quota.label')}
        value={vcpu(view.quota)}
        unknown={quotaReason(t, view.quotaStatus, view.namespace)}
        testId="subscription-quota"
      >
        {view.quota !== null && (
          <p className="text-2xs text-muted-foreground">
            {t('admin.subscription.quota.source', {
              namespace: view.namespace ?? 'graal-run',
              key: view.quotaKey ?? 'limits.cpu',
            })}
          </p>
        )}
        {view.quotaOverSubscribed && (
          <p
            className="flex items-start gap-1.5 text-2xs text-warning-text"
            data-testid="subscription-quota-over"
          >
            <TriangleAlertIcon className="mt-0.5 size-3.5 shrink-0" aria-hidden />
            {t('admin.subscription.quota.overSubscribed')}
          </p>
        )}
      </Indicator>
      <Indicator
        icon={CpuIcon}
        label={t('admin.subscription.peak.label')}
        value={vcpu(view.peak)}
        unknown={t('admin.subscription.peak.unknown')}
        testId="subscription-peak"
      >
        {peakAt && (
          <p className="text-2xs text-muted-foreground">
            {t('admin.subscription.peak.at', {
              date: new Intl.DateTimeFormat(i18n.language, {
                dateStyle: 'medium',
                timeStyle: 'short',
              }).format(peakAt),
            })}
          </p>
        )}
        {view.peak !== null && view.subscribed !== null && (
          <UsageMeter
            current={view.peak}
            limit={view.subscribed}
            label={t('admin.subscription.peak.meter')}
            unit={t('admin.subscription.vcpu')}
            testId="subscription-peak-meter"
          />
        )}
        {view.inUse !== null && (
          <p className="text-2xs text-muted-foreground">
            {t('admin.subscription.peak.inUse', { value: formatVcpu(view.inUse, i18n.language) })}
          </p>
        )}
        {view.peakOverSubscribed && (
          <p
            className={cn('flex items-start gap-1.5 text-2xs text-warning-text')}
            data-testid="subscription-peak-over"
          >
            <TriangleAlertIcon className="mt-0.5 size-3.5 shrink-0" aria-hidden />
            {t('admin.subscription.peak.overSubscribed')}
          </p>
        )}
      </Indicator>
    </div>
  );
}

/**
 * La page « Abonnement » d'une installation `self-hosted` (ADR 0089, décision 4, chantier 5) : vCPU souscrits auprès
 * de l'éditeur, quota CPU du namespace des runs, pic réellement alloué sur la période — `GET /subscription-usage`.
 * Un inconnu n'est jamais 0 : l'indicateur dit « inconnu » et pourquoi. En `saas` l'entrée n'existe pas, et l'URL
 * ouverte à la main montre « fonction indisponible » (501, sans rouge).
 */
export function SubscriptionPage({
  tenantId,
  period,
  onPeriodChange,
}: {
  tenantId: string;
  period: UsagePeriod;
  onPeriodChange: (period: UsagePeriod) => void;
}) {
  const { t } = useTranslation();
  const range = useRange(period);
  const usage = useQuery(subscriptionUsageQuery(tenantId, range));
  const view = usage.data ? subscriptionView(usage.data) : undefined;
  return (
    <div className="space-y-4 px-6 pt-5 pb-8" data-testid="subscription-page">
      <PageHeader
        title={t('admin.subscription.title')}
        description={t('admin.subscription.subtitle')}
        actions={<PeriodSelect value={period} onChange={onPeriodChange} />}
      />
      {usage.isPending ? (
        <ResourceState kind="loading" rows={3} />
      ) : usage.error ? (
        <ResourceState
          kind={classifyError(usage.error)}
          detail={errorDetail(usage.error)}
          error={usage.error}
        />
      ) : view ? (
        <>
          <Indicators view={view} />
          {view.unsized.length > 0 && (
            <p
              className="flex max-w-3xl items-start gap-2 text-2xs text-warning-text"
              data-testid="subscription-unsized"
            >
              <TriangleAlertIcon className="mt-0.5 size-3.5 shrink-0" aria-hidden />
              {t('admin.subscription.unsized', {
                types: view.unsized.join(', '),
                count: view.unsized.length,
              })}
            </p>
          )}
          <p className="max-w-3xl text-2xs text-muted-foreground">{t('admin.subscription.method')}</p>
        </>
      ) : null}
    </div>
  );
}
