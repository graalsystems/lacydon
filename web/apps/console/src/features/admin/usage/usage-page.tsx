// SPDX-License-Identifier: Apache-2.0
import { useQuery } from '@tanstack/react-query';
import { Link } from '@tanstack/react-router';
import type { TFunction } from 'i18next';
import { TriangleAlertIcon } from 'lucide-react';
import { useMemo } from 'react';
import { useTranslation } from 'react-i18next';
import { projectQuery, projectsQuery } from '@/api/queries';
import { asPage, PageHeader, ResourceListPage, type ListColumn } from '@/components/patterns';
import { Select, SelectContent, SelectItem, SelectTrigger, SelectValue } from '@/components/ui/select';
import { Tooltip, TooltipContent, TooltipTrigger } from '@/components/ui/tooltip';
import { cn } from '@/lib/utils';
import { adminHref } from '../admin-href';
import { CostOverview, UsageLines } from './cost-overview';
import { useRange } from './use-range';
import { costsByProjectQuery } from './usage-api';
import {
  formatHours,
  formatMoney,
  formatRatio,
  projectCostRows,
  USAGE_PERIODS,
  utilizationLevel,
  type ProjectCostRow,
  type UsagePeriod,
} from './usage-model';

/** Screen period: a single selector, above everything it filters (`dataviz` skill). */
export function PeriodSelect({
  value,
  onChange,
}: {
  value: UsagePeriod;
  onChange: (period: UsagePeriod) => void;
}) {
  const { t } = useTranslation();
  return (
    <Select value={String(value)} onValueChange={(next) => onChange(Number(next) as UsagePeriod)}>
      <SelectTrigger
        size="sm"
        className="h-8 w-44"
        aria-label={t('admin.usage.period')}
        data-testid="usage-period"
      >
        <SelectValue />
      </SelectTrigger>
      <SelectContent>
        {USAGE_PERIODS.map((period) => (
          <SelectItem key={period} value={String(period)}>
            {t('admin.usage.periods.days', { count: period })}
          </SelectItem>
        ))}
      </SelectContent>
    </Select>
  );
}

const PRODUCT_TYPES = ['INSTANCE', 'EGRESS', 'LOGS', 'SUPPORT'] as const;
/** A known type is translated; a new backend type stays as is, never filed elsewhere. */
const productTypeLabel = (type: string, t: TFunction) => {
  const known = PRODUCT_TYPES.find((candidate) => candidate === type);
  return known ? t(`admin.usage.productTypes.${known}`) : type;
};

/** The breakdown of a row by product type (`by_type`), without the types at zero. */
function CostBreakdown({ row }: { row: ProjectCostRow }) {
  const { t, i18n } = useTranslation();
  if (row.byType.length === 0) return <span className="text-muted-foreground">—</span>;
  return (
    <span className="inline-flex flex-wrap gap-x-3 gap-y-0.5 text-xs text-muted-foreground">
      {row.byType.map((entry) => (
        <span key={entry.type} data-cost-type={entry.type}>
          {productTypeLabel(entry.type, t)}{' '}
          <span className="text-foreground tabular-nums">
            {formatMoney(entry.amount, row.currency, i18n.language)}
          </span>
        </span>
      ))}
    </span>
  );
}

/** Products consumed without a price (counted as zero): a warning, never an invented amount. */
function Unpriced({ row }: { row: ProjectCostRow }) {
  const { t } = useTranslation();
  if (row.unpriced.length === 0) return <span className="text-muted-foreground">—</span>;
  return (
    <span
      className="inline-flex items-start gap-1.5 text-xs text-warning-text"
      title={row.unpriced.join('\n')}
      data-testid={`usage-unpriced-${row.key || 'none'}`}
    >
      <TriangleAlertIcon className="mt-0.5 size-3.5 shrink-0" aria-hidden />
      <span className="min-w-0">
        <span className="block">{t('admin.usage.unpriced.count', { count: row.unpriced.length })}</span>
        <span className="block truncate font-mono text-2xs">{row.unpriced.join(', ')}</span>
      </span>
    </span>
  );
}

/**
 * The utilization rate of a row (ADR 0089, workstream 4): the CPU percentage, soft alert below 30% (color AND
 * icon, never color alone); the tooltip details allocated and used, CPU and memory, and the coverage of the
 * measurement. "not measured" when nothing was recorded — never 0%.
 */
function UtilizationCell({ row }: { row: ProjectCostRow }) {
  const { t, i18n } = useTranslation();
  const u = row.utilization;
  if (!u) return <span className="text-muted-foreground">—</span>;
  const level = utilizationLevel(u.cpu);
  const lang = i18n.language;
  const testId = `usage-utilization-${row.key || 'none'}`;
  return (
    <Tooltip>
      <TooltipTrigger asChild>
        <button
          // A button with no action: the tooltip also opens from the keyboard (only the first cell is the row's link).
          type="button"
          className={cn(
            'inline-flex cursor-default items-center gap-1 rounded-sm text-table tabular-nums outline-none focus-visible:ring-2 focus-visible:ring-ring',
            level === 'low'
              ? 'text-warning-text'
              : level === 'unknown'
                ? 'text-muted-foreground italic'
                : 'text-foreground',
          )}
          aria-label={
            u.cpu === null
              ? t('admin.usage.utilization.unmeasuredLabel')
              : t('admin.usage.utilization.label', { ratio: formatRatio(u.cpu, lang) })
          }
          data-testid={testId}
          data-level={level}
        >
          {level === 'low' && <TriangleAlertIcon className="size-3.5 shrink-0" aria-hidden />}
          {u.cpu === null ? t('admin.usage.utilization.unmeasured') : formatRatio(u.cpu, lang)}
        </button>
      </TooltipTrigger>
      <TooltipContent
        className="flex max-w-80 flex-col items-start gap-1 text-left"
        data-testid={`${testId}-details`}
      >
        <p>
          {u.cpu === null || u.cpuUsed === null
            ? t('admin.usage.utilization.cpuUnmeasured', { allocated: formatHours(u.cpuAllocated, lang) })
            : t('admin.usage.utilization.cpu', {
                used: formatHours(u.cpuUsed, lang),
                allocated: formatHours(u.cpuAllocated, lang),
                ratio: formatRatio(u.cpu, lang),
              })}
        </p>
        {u.memoryAllocated !== null && (
          <p>
            {u.memory === null || u.memoryUsed === null
              ? t('admin.usage.utilization.memoryUnmeasured', {
                  allocated: formatHours(u.memoryAllocated, lang),
                })
              : t('admin.usage.utilization.memory', {
                  used: formatHours(u.memoryUsed, lang),
                  allocated: formatHours(u.memoryAllocated, lang),
                  ratio: formatRatio(u.memory, lang),
                })}
          </p>
        )}
        {u.coverage !== null && u.cpu !== null && (
          <p>{t('admin.usage.utilization.coverage', { coverage: formatRatio(u.coverage, lang) })}</p>
        )}
        {level === 'low' && <p>{t('admin.usage.utilization.low')}</p>}
      </TooltipContent>
    </Tooltip>
  );
}

/**
 * TENANT usage and costs (porting README #88), then per project (#29: each row leads to the project's
 * costs). `GET /costs` and `GET /usages`, `tenant` dimension; "Costs per project" in ONE call,
 * `GET /costs/projects` (F8.12, 2026-10-10): amount, breakdown by type, unpriced products, and
 * a "No project" row for usage attached to no project.
 *
 * Review FI-14: the backend's `graal` context has NO price list (`init-data-price.csv` reduced
 * to its header) — live, all amounts are €0 until the price list is seeded.
 */
export function UsagePage({
  tenantId,
  period,
  onPeriodChange,
}: {
  tenantId: string;
  period: UsagePeriod;
  onPeriodChange: (period: UsagePeriod) => void;
}) {
  const { t, i18n } = useTranslation();
  const range = useRange(period);
  const projects = useQuery(projectsQuery(tenantId));

  const costs = useQuery(costsByProjectQuery(tenantId, range));
  // Names come from `GET /projects` WHEN it is readable: without it, the raw id stays displayed.
  const rows = useMemo(
    () => projectCostRows(costs.data, projects.data?.items),
    [costs.data, projects.data?.items],
  );
  const unpricedRows = rows.filter((row) => row.unpriced.length > 0).length;

  const columns: ListColumn<ProjectCostRow>[] = [
    {
      id: 'name',
      header: t('admin.usage.columns.project'),
      sortValue: (row) => row.name ?? row.projectId ?? '',
      cell: (row) =>
        row.projectId ? (
          <span className="inline-flex min-w-0 flex-col">
            <span className="truncate text-foreground">{row.name ?? row.projectId}</span>
            {row.name && (
              <span className="truncate font-mono text-2xs text-muted-foreground">{row.projectId}</span>
            )}
          </span>
        ) : (
          <span className="text-muted-foreground italic" data-testid="usage-projects-none">
            {t('admin.usage.noProject')}
          </span>
        ),
    },
    {
      id: 'cost',
      header: t('admin.usage.columns.cost'),
      align: 'end',
      sortValue: (row) => row.amount,
      cell: (row) => (
        <span className="text-foreground tabular-nums">
          {formatMoney(row.amount, row.currency, i18n.language)}
        </span>
      ),
    },
    {
      id: 'breakdown',
      header: t('admin.usage.columns.breakdown'),
      cell: (row) => <CostBreakdown row={row} />,
    },
    {
      id: 'utilization',
      header: t('admin.usage.columns.utilization'),
      align: 'end',
      sortValue: (row) => row.utilization?.cpu ?? -1,
      cell: (row) => <UtilizationCell row={row} />,
    },
    {
      id: 'unpriced',
      header: t('admin.usage.columns.unpriced'),
      cell: (row) => <Unpriced row={row} />,
    },
  ];

  return (
    <div className="space-y-2" data-testid="usage-page">
      <div className="space-y-4 px-6 pt-5">
        <PageHeader
          title={t('admin.usage.title')}
          description={t('admin.usage.subtitle')}
          actions={<PeriodSelect value={period} onChange={onPeriodChange} />}
        />
        <CostOverview
          tenantId={tenantId}
          dimension={{ kind: 'tenant' }}
          range={range}
          testId="usage-tenant"
        />
      </div>
      <ResourceListPage<ProjectCostRow>
        title={t('admin.usage.byProject')}
        description={`${t('admin.usage.byProjectHint')} ${t('admin.usage.utilization.method')}`}
        meta={
          unpricedRows > 0 ? (
            <p
              className="flex max-w-2xl items-start gap-2 text-2xs text-warning-text"
              data-testid="usage-projects-unpriced"
            >
              <TriangleAlertIcon className="mt-0.5 size-3.5 shrink-0" aria-hidden />
              {t('admin.usage.unpriced.note', { count: unpricedRows })}
            </p>
          ) : undefined
        }
        state={{
          isPending: costs.isPending,
          error: costs.error,
          data: asPage(costs.data ? rows : undefined),
        }}
        columns={columns}
        rowKey={(row) => row.key || 'none'}
        rowHref={(row) => (row.projectId ? adminHref.projectCosts(tenantId, row.projectId) : undefined)}
        defaultSort={null}
        pagination={{ mode: 'client', size: 20 }}
        empty={{
          title: t('admin.usage.byProjectEmpty.title'),
          description: t('admin.usage.byProjectEmpty.description'),
        }}
        testId="usage-projects"
      />
      <UsageLines tenantId={tenantId} dimension={{ kind: 'tenant' }} range={range} testId="usage-lines" />
    </div>
  );
}

/** Costs of ONE project (porting README #29): same view, `project` dimension. */
export function ProjectCostsPage({
  tenantId,
  projectId,
  period,
  onPeriodChange,
}: {
  tenantId: string;
  projectId: string;
  period: UsagePeriod;
  onPeriodChange: (period: UsagePeriod) => void;
}) {
  const { t } = useTranslation();
  const range = useRange(period);
  const project = useQuery(projectQuery(tenantId, projectId));
  const dimension = { kind: 'project' as const, projectId };
  return (
    <div className="space-y-2" data-testid="project-costs-page">
      <div className="space-y-4 px-6 pt-5">
        <PageHeader
          title={
            project.data?.name
              ? t('admin.usage.projectTitle', { project: project.data.name })
              : t('admin.usage.projectTitle', { context: 'unnamed' })
          }
          description={
            <>
              {t('admin.usage.projectSubtitle')}{' '}
              <Link to={adminHref.usage(tenantId)} className="text-primary-text hover:underline">
                {t('admin.usage.backToTenant')}
              </Link>
            </>
          }
          actions={<PeriodSelect value={period} onChange={onPeriodChange} />}
        />
        <CostOverview tenantId={tenantId} dimension={dimension} range={range} testId="project-costs" />
      </div>
      <UsageLines tenantId={tenantId} dimension={dimension} range={range} testId="project-usage-lines" />
    </div>
  );
}
