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

/** Période de l'écran : un seul sélecteur, au-dessus de tout ce qu'il filtre (skill `dataviz`). */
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
/** Un type connu est traduit ; un type nouveau du backend reste tel quel, jamais rangé ailleurs. */
const productTypeLabel = (type: string, t: TFunction) => {
  const known = PRODUCT_TYPES.find((candidate) => candidate === type);
  return known ? t(`admin.usage.productTypes.${known}`) : type;
};

/** La ventilation d'une ligne par type de produit (`by_type`), sans les types à zéro. */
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

/** Les produits consommés sans prix (comptés à zéro) : un avertissement, jamais un montant inventé. */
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
 * Le taux d'utilisation d'une ligne (ADR 0089, chantier 4) : le pourcentage CPU, en alerte douce sous 30 % (couleur ET
 * icône, jamais la couleur seule) ; l'infobulle détaille alloué et utilisé, CPU et mémoire, et la couverture de la
 * mesure. « non mesurée » quand rien n'a été relevé — jamais 0 %.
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
          // Un bouton sans action : l'infobulle s'ouvre aussi au clavier (seule la première cellule est le lien de la ligne).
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
 * Usage et coûts du TENANT (porting README #88), puis par projet (#29 : chaque ligne mène aux coûts
 * du projet). `GET /costs` et `GET /usages`, dimension `tenant` ; « Coûts par projet » en UN appel,
 * `GET /costs/projects` (F8.12, 2026-10-10) : montant, ventilation par type, produits non tarifés, et
 * une ligne « Sans projet » pour l'usage rattaché à aucun projet.
 *
 * Revue FI-14 : le contexte `graal` du backend n'a AUCUNE grille de prix (`init-data-price.csv` réduit
 * à son en-tête) — en live, tous les montants valent 0 € tant que la grille n'est pas seedée.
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
  // Les noms viennent de `GET /projects` QUAND il est lisible : sans lui, l'id brut reste affiché.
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

/** Coûts d'UN projet (porting README #29) : même vue, dimension `project`. */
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
