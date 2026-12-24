// SPDX-License-Identifier: Apache-2.0
import { useQuery } from '@tanstack/react-query';
import { Link } from '@tanstack/react-router';
import type { TFunction } from 'i18next';
import { useTranslation } from 'react-i18next';
import {
  asPage,
  classifyError,
  errorDetail,
  ResourceListPage,
  ResourceState,
  type ListColumn,
} from '@/components/patterns';
import { formatNumber, formatRelative } from '@/lib/format';
import { billingHref } from '@/features/billing/billing-href';
import { adminHref } from '../admin-href';
import { CostChart } from './cost-chart';
import { costStatsQuery, usagesQuery, type CostDimension, type CostRange } from './usage-api';
import {
  aggregateUsages,
  costBuckets,
  costByType,
  costTotal,
  formatMoney,
  type UsageLine,
} from './usage-model';

/** Label of a product type; a type unknown to the contract is shown as is. */
function productTypeLabel(t: TFunction, type: string): string {
  switch (type) {
    case 'INSTANCE':
      return t('admin.usage.productTypes.INSTANCE');
    case 'EGRESS':
      return t('admin.usage.productTypes.EGRESS');
    case 'LOGS':
      return t('admin.usage.productTypes.LOGS');
    case 'SUPPORT':
      return t('admin.usage.productTypes.SUPPORT');
    default:
      return type;
  }
}

/** "Label / value" tile (`dataviz` skill, stat tile): the value in proportional figures. */
function StatTile({ label, value, testId }: { label: string; value: string; testId?: string }) {
  return (
    <div className="min-w-36 space-y-1 rounded-lg border bg-surface-1 px-4 py-3" data-testid={testId}>
      <p className="text-2xs text-muted-foreground">{label}</p>
      <p className="text-lg font-semibold text-foreground">{value}</p>
    </div>
  );
}

/**
 * The calculation rule, stated where minutes and amounts are displayed (ADR 0089): the started minute, from the
 * actual start to the end — with the link to the price list ("Rates"), readable by any member of the tenant.
 */
export function BillingRule({ tenantId, testId }: { tenantId: string; testId?: string }) {
  const { t } = useTranslation();
  return (
    <p className="text-2xs text-muted-foreground" data-testid={testId}>
      {t('admin.usage.billingRule')}{' '}
      <Link to={billingHref.pricing(tenantId)} className="text-primary-text hover:underline">
        {t('admin.usage.seePricing')}
      </Link>
    </p>
  );
}

/**
 * Total amount, breakdown by product type and cost per period of one DIMENSION (the tenant or
 * a project) over a period. `GET /costs` answers 501 if billing is switched off: the pattern's
 * "feature unavailable" state, without red.
 */
export function CostOverview({
  tenantId,
  dimension,
  range,
  testId = 'cost-overview',
}: {
  tenantId: string;
  dimension: CostDimension;
  range: CostRange;
  testId?: string;
}) {
  const { t, i18n } = useTranslation();
  const stats = useQuery(costStatsQuery(tenantId, dimension, range));
  if (stats.isPending) return <ResourceState kind="loading" rows={3} />;
  if (stats.error)
    return (
      <ResourceState
        kind={classifyError(stats.error)}
        detail={errorDetail(stats.error)}
        error={stats.error}
      />
    );

  const { amount, currency } = costTotal(stats.data);
  const { unit, buckets } = costBuckets(stats.data);
  return (
    <section className="space-y-4 rounded-xl border bg-surface-1 p-4" data-testid={testId}>
      <div className="flex flex-wrap gap-3">
        <StatTile
          label={t('admin.usage.total')}
          value={formatMoney(amount, currency, i18n.language)}
          testId={`${testId}-total`}
        />
        {costByType(stats.data).map((entry) => (
          <StatTile
            key={entry.type}
            label={productTypeLabel(t, entry.type)}
            value={formatMoney(entry.amount, currency, i18n.language)}
          />
        ))}
      </div>
      <CostChart buckets={buckets} unit={unit} currency={currency} testId={`${testId}-chart`} />
      <BillingRule tenantId={tenantId} testId={`${testId}-rule`} />
    </section>
  );
}

/** "1,234 min (20.6 h)", "12.5 GB": the billing unit, readable. */
function quantityText(line: UsageLine, t: TFunction, locale: string): string {
  if (line.unit === 'minutes')
    return t('admin.usage.quantity.minutes', {
      minutes: formatNumber(line.quantity, locale),
      hours: formatNumber(Math.round((line.quantity / 60) * 10) / 10, locale),
    });
  if (line.unit === 'gigabytes')
    return t('admin.usage.quantity.gigabytes', { value: formatNumber(line.quantity, locale) });
  return formatNumber(line.quantity, locale);
}

/** Consumption grouped by product type and reference (`GET /usages`). */
export function UsageLines({
  tenantId,
  dimension,
  range,
  testId = 'usage-lines',
}: {
  tenantId: string;
  dimension: CostDimension;
  range: CostRange;
  testId?: string;
}) {
  const { t, i18n } = useTranslation();
  const usages = useQuery(usagesQuery(tenantId, dimension, range));
  const lines = usages.data ? aggregateUsages(usages.data) : undefined;
  const now = new Date();

  const columns: ListColumn<UsageLine>[] = [
    {
      id: 'type',
      header: t('admin.usage.columns.type'),
      sortValue: (line) => line.type,
      cell: (line) => <span className="text-foreground">{productTypeLabel(t, line.type)}</span>,
    },
    {
      id: 'reference',
      header: t('admin.usage.columns.reference'),
      sortValue: (line) => line.reference,
      cell: (line) =>
        line.type === 'INSTANCE' ? (
          <Link
            to={adminHref.instanceType(tenantId, line.reference)}
            className="font-mono text-xs text-primary-text hover:underline"
          >
            {line.reference}
          </Link>
        ) : (
          <span className="font-mono text-xs text-muted-foreground">{line.reference}</span>
        ),
    },
    {
      id: 'quantity',
      header: t('admin.usage.columns.quantity'),
      align: 'end',
      sortValue: (line) => line.quantity,
      cell: (line) => <span className="tabular-nums">{quantityText(line, t, i18n.language)}</span>,
    },
    {
      id: 'jobs',
      header: t('admin.usage.columns.jobs'),
      align: 'end',
      sortValue: (line) => line.jobs,
      cell: (line) => <span className="text-muted-foreground tabular-nums">{line.jobs || '—'}</span>,
    },
    {
      id: 'last',
      header: t('admin.usage.columns.last'),
      align: 'end',
      className: 'whitespace-nowrap',
      sortValue: (line) => line.last ?? '',
      cell: (line) => (
        <span className="text-muted-foreground">
          {line.last ? formatRelative(new Date(line.last), now, i18n.language) : '—'}
        </span>
      ),
    },
  ];

  return (
    <ResourceListPage<UsageLine>
      title={t('admin.usage.linesTitle')}
      description={t('admin.usage.linesSubtitle')}
      state={{ isPending: usages.isPending, error: usages.error, data: asPage(lines) }}
      columns={columns}
      rowKey={(line) => line.key}
      defaultSort={{ columnId: 'quantity', direction: 'desc' }}
      pagination={{ mode: 'client', size: 20 }}
      empty={{
        title: t('admin.usage.emptyLines.title'),
        description: t('admin.usage.emptyLines.description'),
      }}
      testId={testId}
    />
  );
}
