// SPDX-License-Identifier: Apache-2.0
import { keepPreviousData, useQuery } from '@tanstack/react-query';
import type { TFunction } from 'i18next';
import { CalculatorIcon, InfoIcon, PlusIcon, TriangleAlertIcon, XIcon } from 'lucide-react';
import { useEffect, useMemo, useState } from 'react';
import { useTranslation } from 'react-i18next';
import {
  asPage,
  classifyError,
  errorDetail,
  PageHeader,
  ResourceListPage,
  ResourceState,
  type ListColumn,
} from '@/components/patterns';
import { Button } from '@/components/ui/button';
import { Input } from '@/components/ui/input';
import { Select, SelectContent, SelectItem, SelectTrigger, SelectValue } from '@/components/ui/select';
import { adminHref } from '@/features/admin/admin-href';
import { instanceTypesFullQuery } from '@/features/admin/infrastructures/infrastructure-api';
import { billingMode } from '@/features/admin/subscription/subscription-model';
import { formatNumber } from '@/lib/format';
import { cn } from '@/lib/utils';
import { estimationQuery, pricesQuery } from './pricing-api';
import {
  add,
  billedMinutes,
  chargePerMinute,
  estimationView,
  formatAmount,
  formatMemory,
  isComplete,
  MINUTES_PER_DAY,
  MINUTES_PER_HOUR,
  newLineId,
  otherPrices,
  PRICE_DIGITS,
  pricingRows,
  toEstimationRequest,
  ZERO,
  type ChargeLine,
  type PricingRow,
} from './pricing-model';

/** Le type proposé à la première ligne : une instance d'usage général de taille moyenne, sinon la première de la grille. */
const DEFAULT_REFERENCE = 'Standard_General_G1_v1';

/** Une ligne telle que saisie : nombres gardés en texte (un champ vidé ne devient pas « 0 » sous le curseur). */
type LineInput = { id: string; reference: string; instances: string; minutes: string };

const toLine = (input: LineInput): ChargeLine => ({
  id: input.id,
  reference: input.reference,
  instances: Number(input.instances),
  minutes: Number(input.minutes),
});

/** Une valeur qui ne change qu'après `delay` ms de calme : la calculatrice ne poste pas une estimation par frappe. */
function useDebounced<T>(value: T, delay = 300): T {
  const [debounced, setDebounced] = useState(value);
  useEffect(() => {
    const timer = window.setTimeout(() => setDebounced(value), delay);
    return () => window.clearTimeout(timer);
  }, [value, delay]);
  return debounced;
}

const FAMILIES = [
  'development',
  'general',
  'compute-optimized',
  'compute',
  'memory-optimized',
  'memory',
  'gpu',
] as const;
const isFamily = (family: string): family is (typeof FAMILIES)[number] =>
  (FAMILIES as readonly string[]).includes(family);

/** Une famille connue est traduite ; une famille nouvelle du catalogue reste telle quelle, jamais rangée ailleurs. */
function familyLabel(t: TFunction, family: string | null): string {
  if (!family) return t('billing.pricing.none');
  return isFamily(family) ? t(`billing.pricing.families.${family}`) : family;
}

const OTHER_TYPES = ['EGRESS', 'LOGS', 'SUPPORT'] as const;
const otherLabel = (t: TFunction, type: string): string => {
  const known = OTHER_TYPES.find((candidate) => candidate === type);
  return known ? t(`billing.pricing.others.${known}`) : type;
};

/** « Standard_General_G1_v1 · 2 vCPU · 8 Go » : de quoi choisir sans ouvrir le catalogue. */
function rowLabel(row: PricingRow, locale: string): string {
  const parts = [row.reference];
  if (row.cpus !== null) parts.push(`${formatNumber(row.cpus, locale)} vCPU`);
  const memory = formatMemory(row.memory, locale);
  if (memory) parts.push(memory);
  if (row.gpus) parts.push(`${formatNumber(row.gpus, locale)} GPU`);
  return parts.join(' · ');
}

/**
 * La calculatrice : des charges (type, instances, minutes) → coût par minute de chacune (la grille), coût de chacune
 * et total HT (`POST /estimations`, le backend). Une seule source de calcul pour le montant : graal-api, qui applique
 * la règle de la facture (`CostManager`) ; la formule locale ne sert qu'à vérifier que l'estimation reçue correspond à
 * la grille affichée.
 *
 * Champs posés avec les primitives `ui` et non `ResourceForm` : ce n'est pas un formulaire qui écrit une ressource,
 * c'est un outil de calcul qui se met à jour à chaque saisie, avec un nombre de lignes variable.
 */
function Calculator({ tenantId, rows }: { tenantId: string; rows: PricingRow[] }) {
  const { t, i18n } = useTranslation();
  const locale = i18n.language;
  const priced = useMemo(() => new Set(rows.map((row) => row.reference)), [rows]);
  const byReference = useMemo(() => new Map(rows.map((row) => [row.reference, row])), [rows]);
  const defaultReference = priced.has(DEFAULT_REFERENCE) ? DEFAULT_REFERENCE : (rows[0]?.reference ?? '');
  const [inputs, setInputs] = useState<LineInput[]>(() => [
    { id: newLineId(), reference: defaultReference, instances: '1', minutes: String(MINUTES_PER_HOUR) },
  ]);

  const lines = useMemo(() => inputs.map(toLine), [inputs]);
  // La demande part en texte (clé stable) et ne part qu'après une pause de saisie.
  const requestText = useMemo(() => JSON.stringify(toEstimationRequest(lines, priced)), [lines, priced]);
  const debouncedText = useDebounced(requestText);
  const debouncedLines = useDebounced(lines);
  const request = useMemo(
    () => JSON.parse(debouncedText) as ReturnType<typeof toEstimationRequest>,
    [debouncedText],
  );
  const hasRequest = (request.requests ?? []).length > 0;
  const estimation = useQuery({
    ...estimationQuery(tenantId, request),
    enabled: hasRequest,
    placeholderData: keepPreviousData,
  });
  const settled = hasRequest && requestText === debouncedText && !estimation.isPlaceholderData;
  const view = settled ? estimationView(estimation.data, debouncedLines, rows) : null;

  const perMinuteTotal = lines
    .filter((line) => isComplete(line, priced))
    .reduce((sum, line) => {
      const row = byReference.get(line.reference);
      return row ? add(sum, chargePerMinute(row.monthly, line)) : sum;
    }, ZERO);
  const currency = rows[0]?.currency ?? 'EUR';

  const update = (id: string, patch: Partial<LineInput>) =>
    setInputs((current) => current.map((input) => (input.id === id ? { ...input, ...patch } : input)));

  return (
    <section className="space-y-4 rounded-xl border bg-surface-1 p-4" data-testid="pricing-calculator">
      <div className="space-y-1">
        <h2 className="flex items-center gap-2 text-base font-medium text-foreground">
          <CalculatorIcon className="size-4 text-muted-foreground" aria-hidden />
          {t('billing.pricing.calculator.title')}
        </h2>
        <p className="text-xs text-muted-foreground">{t('billing.pricing.calculator.description')}</p>
      </div>

      <div className="hidden grid-cols-[minmax(0,2.4fr)_minmax(0,0.7fr)_minmax(0,1.8fr)_minmax(0,0.9fr)_minmax(0,0.9fr)_2rem] gap-3 text-2xs text-muted-foreground uppercase md:grid">
        <span>{t('billing.pricing.calculator.type')}</span>
        <span>{t('billing.pricing.calculator.instances')}</span>
        <span>{t('billing.pricing.calculator.minutes')}</span>
        <span className="text-right">{t('billing.pricing.calculator.perMinute')}</span>
        <span className="text-right">{t('billing.pricing.calculator.cost')}</span>
        <span />
      </div>

      <ol className="space-y-3">
        {inputs.map((input, index) => {
          const line = lines[index]!;
          const row = byReference.get(line.reference);
          const complete = isComplete(line, priced);
          const minutes = billedMinutes(line.minutes);
          const amount = view?.byLine.get(line.id);
          const label = t('billing.pricing.calculator.charge', { index: index + 1 });
          return (
            <li
              key={input.id}
              className="grid grid-cols-1 items-start gap-3 rounded-lg border border-transparent md:grid-cols-[minmax(0,2.4fr)_minmax(0,0.7fr)_minmax(0,1.8fr)_minmax(0,0.9fr)_minmax(0,0.9fr)_2rem]"
              data-testid={`pricing-line-${index}`}
              data-complete={complete ? 'true' : 'false'}
            >
              <Select value={input.reference} onValueChange={(reference) => update(input.id, { reference })}>
                <SelectTrigger
                  className="w-full min-w-0"
                  aria-label={`${t('billing.pricing.calculator.type')} — ${label}`}
                  data-testid={`pricing-line-${index}-type`}
                >
                  <SelectValue placeholder={t('billing.pricing.calculator.typePlaceholder')} />
                </SelectTrigger>
                <SelectContent>
                  {rows.map((option) => (
                    <SelectItem key={option.reference} value={option.reference}>
                      {rowLabel(option, locale)}
                    </SelectItem>
                  ))}
                </SelectContent>
              </Select>
              <Input
                type="number"
                inputMode="numeric"
                min={1}
                step={1}
                value={input.instances}
                onChange={(event) => update(input.id, { instances: event.target.value })}
                aria-label={`${t('billing.pricing.calculator.instances')} — ${label}`}
                data-testid={`pricing-line-${index}-instances`}
                className="tabular-nums"
              />
              <div className="space-y-1.5">
                <Input
                  type="number"
                  inputMode="numeric"
                  min={1}
                  step={1}
                  value={input.minutes}
                  onChange={(event) => update(input.id, { minutes: event.target.value })}
                  aria-label={`${t('billing.pricing.calculator.minutes')} — ${label}`}
                  data-testid={`pricing-line-${index}-minutes`}
                  className="tabular-nums"
                />
                <div
                  className="flex flex-wrap items-center gap-1"
                  role="group"
                  aria-label={`${t('billing.pricing.calculator.shortcuts')} — ${label}`}
                >
                  {(
                    [
                      ['oneHour', MINUTES_PER_HOUR],
                      ['eightHours', 8 * MINUTES_PER_HOUR],
                      ['oneDay', MINUTES_PER_DAY],
                      ['thirtyDays', 30 * MINUTES_PER_DAY],
                    ] as const
                  ).map(([key, value]) => (
                    <Button
                      key={key}
                      type="button"
                      variant={minutes === value ? 'secondary' : 'ghost'}
                      size="xs"
                      onClick={() => update(input.id, { minutes: String(value) })}
                      data-testid={`pricing-line-${index}-${key}`}
                    >
                      {t(`billing.pricing.calculator.${key}`)}
                    </Button>
                  ))}
                </div>
                {minutes > 0 && (
                  <p className="text-2xs text-muted-foreground tabular-nums">
                    {t('billing.pricing.calculator.duration', {
                      minutes: formatNumber(minutes, locale),
                      hours: formatNumber(Math.round((minutes / MINUTES_PER_HOUR) * 100) / 100, locale),
                    })}
                  </p>
                )}
              </div>
              <p
                className="pt-1.5 text-right text-table text-muted-foreground tabular-nums"
                data-testid={`pricing-line-${index}-per-minute`}
              >
                {complete && row
                  ? formatAmount(chargePerMinute(row.monthly, line), row.currency, locale, PRICE_DIGITS)
                  : t('billing.pricing.none')}
              </p>
              <p
                className={cn(
                  'pt-1.5 text-right text-table font-medium tabular-nums',
                  amount ? 'text-foreground' : 'text-muted-foreground',
                )}
                data-testid={`pricing-line-${index}-cost`}
              >
                {complete && amount
                  ? formatAmount(amount, view?.currency ?? currency, locale)
                  : t('billing.pricing.none')}
              </p>
              <Button
                type="button"
                variant="ghost"
                size="icon-sm"
                disabled={inputs.length === 1}
                onClick={() =>
                  setInputs((current) => current.filter((candidate) => candidate.id !== input.id))
                }
                aria-label={`${t('billing.pricing.calculator.remove')} — ${label}`}
                data-testid={`pricing-line-${index}-remove`}
              >
                <XIcon aria-hidden />
              </Button>
              {!complete && (
                <p className="text-2xs text-muted-foreground md:col-span-6">
                  {t('billing.pricing.calculator.incomplete')}
                </p>
              )}
            </li>
          );
        })}
      </ol>

      <Button
        type="button"
        variant="outline"
        size="sm"
        onClick={() =>
          setInputs((current) => [
            ...current,
            {
              id: newLineId(),
              reference: defaultReference,
              instances: '1',
              minutes: String(MINUTES_PER_HOUR),
            },
          ])
        }
        data-testid="pricing-add-line"
      >
        <PlusIcon aria-hidden />
        {t('billing.pricing.calculator.add')}
      </Button>

      <div className="flex flex-wrap items-end justify-between gap-4 border-t pt-4">
        <dl className="flex flex-wrap gap-3">
          <div className="min-w-44 space-y-1 rounded-lg border bg-surface-2/40 px-4 py-3">
            <dt className="text-2xs text-muted-foreground">
              {t('billing.pricing.calculator.totalPerMinute')}
            </dt>
            <dd
              className="text-lg font-semibold text-foreground tabular-nums"
              data-testid="pricing-total-per-minute"
            >
              {formatAmount(perMinuteTotal, currency, locale, PRICE_DIGITS)}
            </dd>
          </div>
          <div className="min-w-44 space-y-1 rounded-lg border bg-surface-2/40 px-4 py-3">
            <dt className="text-2xs text-muted-foreground">{t('billing.pricing.calculator.total')}</dt>
            <dd
              className="text-lg font-semibold text-foreground tabular-nums"
              data-testid="pricing-total"
              data-state={view ? 'ready' : hasRequest ? 'computing' : 'empty'}
            >
              {view
                ? formatAmount(view.total, view.currency, locale, 2, 2)
                : hasRequest
                  ? t('billing.pricing.calculator.computing')
                  : t('billing.pricing.none')}
            </dd>
          </div>
        </dl>
        <div className="max-w-md space-y-1 text-2xs text-muted-foreground">
          {view && (
            <p data-testid="pricing-total-exact">
              {t('billing.pricing.calculator.exact', {
                amount: formatAmount(view.total, view.currency, locale, 2, 6),
              })}
            </p>
          )}
          <p>{t('billing.pricing.calculator.source')}</p>
        </div>
      </div>

      {!hasRequest && (
        <p className="text-xs text-muted-foreground">{t('billing.pricing.calculator.nothing')}</p>
      )}
      {estimation.error && !estimation.isFetching ? (
        <ResourceState
          kind={classifyError(estimation.error)}
          detail={errorDetail(estimation.error)}
          error={estimation.error}
        />
      ) : null}
      {view?.mismatch && (
        <p className="flex items-start gap-2 text-xs text-warning-text" data-testid="pricing-mismatch">
          <TriangleAlertIcon className="mt-0.5 size-3.5 shrink-0" aria-hidden />
          {t('billing.pricing.calculator.mismatch')}
        </p>
      )}
    </section>
  );
}

/**
 * La page « Tarifs » (ADR 0089) : la grille à la minute — `GET /prices` (prix mensuel stocké) joint au catalogue
 * `GET /instance-types` (vCPU, mémoire, GPU) — puis la calculatrice. Le libellé suit le modèle de facturation du
 * déploiement (`env.js`, `billingMode`) : `saas` = les tarifs de graal.systems, `self-hosted` = la grille de
 * refacturation interne que pose l'administrateur de la plateforme du client.
 */
export function PricingPage({ tenantId }: { tenantId: string }) {
  const { t, i18n } = useTranslation();
  const locale = i18n.language;
  const mode = billingMode() === 'saas' ? 'saas' : 'selfHosted';
  const prices = useQuery(pricesQuery(tenantId));
  const instanceTypes = useQuery(instanceTypesFullQuery(tenantId));
  // Le catalogue n'apporte que les tailles : illisible, la grille s'affiche quand même (taille « — »).
  const catalogReady = !instanceTypes.isPending;
  const rows = useMemo(() => pricingRows(prices.data, instanceTypes.data), [prices.data, instanceTypes.data]);
  const others = useMemo(() => otherPrices(prices.data), [prices.data]);

  const columns: ListColumn<PricingRow>[] = [
    {
      id: 'type',
      header: t('billing.pricing.grid.columns.type'),
      sortValue: (row) => row.reference,
      cell: (row) => (
        <span className="inline-flex min-w-0 items-center gap-1.5">
          <span className="truncate font-mono text-xs text-foreground">{row.reference}</span>
          {row.unsized && (
            <InfoIcon
              className="size-3.5 shrink-0 text-muted-foreground"
              aria-label={t('billing.pricing.grid.unsized')}
              data-testid={`pricing-unsized-${row.reference}`}
            />
          )}
        </span>
      ),
    },
    {
      id: 'family',
      header: t('billing.pricing.grid.columns.family'),
      sortValue: (row) => row.family ?? '',
      cell: (row) => <span className="text-muted-foreground">{familyLabel(t, row.family)}</span>,
    },
    {
      id: 'vcpu',
      header: t('billing.pricing.grid.columns.vcpu'),
      align: 'end',
      sortValue: (row) => row.cpus ?? -1,
      cell: (row) => (
        <span className="tabular-nums">
          {row.cpus === null ? t('billing.pricing.none') : formatNumber(row.cpus, locale)}
        </span>
      ),
    },
    {
      id: 'memory',
      header: t('billing.pricing.grid.columns.memory'),
      align: 'end',
      cell: (row) => (
        <span className="tabular-nums">{formatMemory(row.memory, locale) ?? t('billing.pricing.none')}</span>
      ),
    },
    {
      id: 'gpu',
      header: t('billing.pricing.grid.columns.gpu'),
      align: 'end',
      sortValue: (row) => row.gpus ?? 0,
      cell: (row) =>
        row.gpus ? (
          <span className="tabular-nums">
            {t('billing.pricing.gpus', { count: row.gpus })}
            {row.gpuMemory && (
              <span className="text-muted-foreground"> · {formatMemory(row.gpuMemory, locale)}</span>
            )}
          </span>
        ) : (
          <span className="text-muted-foreground">{t('billing.pricing.none')}</span>
        ),
    },
    {
      id: 'perMinute',
      header: t('billing.pricing.grid.columns.perMinute'),
      align: 'end',
      sortValue: (row) => Number(row.perMinute.n) / Number(row.perMinute.d),
      cell: (row) => (
        <span
          className="font-medium text-foreground tabular-nums"
          data-testid={`pricing-minute-${row.reference}`}
        >
          {formatAmount(row.perMinute, row.currency, locale, PRICE_DIGITS)}
        </span>
      ),
    },
    {
      id: 'perHour',
      header: t('billing.pricing.grid.columns.perHour'),
      align: 'end',
      sortValue: (row) => Number(row.perHour.n) / Number(row.perHour.d),
      cell: (row) => (
        <span className="tabular-nums" data-testid={`pricing-hour-${row.reference}`}>
          {formatAmount(row.perHour, row.currency, locale, 2, PRICE_DIGITS)}
        </span>
      ),
    },
    {
      id: 'monthly',
      header: t('billing.pricing.grid.columns.monthly'),
      align: 'end',
      cell: (row) => (
        <span className="text-muted-foreground tabular-nums">
          {formatAmount(row.monthly, row.currency, locale, 2, 2)}
        </span>
      ),
    },
  ];

  const families = [
    ...new Set(rows.map((row) => row.family).filter((family): family is string => Boolean(family))),
  ];

  return (
    <div className="space-y-2" data-testid="pricing-page" data-mode={mode}>
      <div className="space-y-4 px-6 pt-5">
        <PageHeader
          title={t(`billing.pricing.title.${mode}`)}
          description={t(`billing.pricing.subtitle.${mode}`)}
        />
        <p
          className="flex max-w-4xl items-start gap-2 rounded-lg border bg-info-subtle px-3 py-2 text-xs text-info-text"
          data-testid="pricing-rule"
        >
          <InfoIcon className="mt-0.5 size-3.5 shrink-0" aria-hidden />
          {t('billing.pricing.rule')}
        </p>
        {prices.isPending || !catalogReady ? (
          <ResourceState kind="loading" rows={3} />
        ) : prices.error ? null : rows.length > 0 ? (
          <Calculator tenantId={tenantId} rows={rows} />
        ) : null}
      </div>
      <ResourceListPage<PricingRow>
        title={t(`billing.pricing.grid.title.${mode}`)}
        description={t('billing.pricing.grid.description')}
        state={{
          isPending: prices.isPending || !catalogReady,
          error: prices.error,
          data: asPage(prices.data ? rows : undefined),
        }}
        columns={columns}
        rowKey={(row) => row.reference}
        rowHref={(row) => (row.unsized ? undefined : adminHref.instanceType(tenantId, row.reference))}
        search={{
          placeholder: t('billing.pricing.grid.searchPlaceholder'),
          text: (row) => `${row.reference} ${row.family ?? ''} ${familyLabel(t, row.family)}`,
        }}
        filters={
          families.length > 1
            ? [
                {
                  id: 'family',
                  label: t('billing.pricing.grid.columns.family'),
                  options: families.map((family) => ({ value: family, label: familyLabel(t, family) })),
                  match: (row, value) => row.family === value,
                },
              ]
            : []
        }
        pagination={{ mode: 'client', size: 50 }}
        empty={{
          title: t(`billing.pricing.grid.empty.${mode}.title`),
          description: t(`billing.pricing.grid.empty.${mode}.description`),
        }}
        testId="pricing-grid"
      />
      {others.length > 0 && (
        <section
          className="mx-6 mb-8 space-y-2 rounded-xl border bg-surface-1 p-4"
          data-testid="pricing-others"
        >
          <h2 className="text-sm font-medium text-foreground">{t('billing.pricing.others.title')}</h2>
          <dl className="grid gap-x-6 gap-y-1 text-xs sm:grid-cols-2">
            {others.map((other) => (
              <div key={`${other.type}/${other.reference}`} className="flex justify-between gap-3">
                <dt className="text-muted-foreground">
                  {otherLabel(t, other.type)} <span className="font-mono text-2xs">{other.reference}</span>
                </dt>
                <dd className="text-foreground tabular-nums">
                  {formatAmount(other.amount, other.currency, locale, 2, PRICE_DIGITS)}
                </dd>
              </div>
            ))}
          </dl>
        </section>
      )}
    </div>
  );
}
