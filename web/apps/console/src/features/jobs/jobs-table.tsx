// SPDX-License-Identifier: Apache-2.0
import { Link } from '@tanstack/react-router';
import {
  ChevronDownIcon,
  ChevronLeftIcon,
  ChevronRightIcon,
  ClockIcon,
  ListFilterIcon,
  MoreHorizontalIcon,
  PlusIcon,
  RefreshCwIcon,
  SearchIcon,
  SparklesIcon,
} from 'lucide-react';
import { useMemo, useState } from 'react';
import { useTranslation } from 'react-i18next';
import { AgentBadge } from '@/components/patterns/agent-badge';
import { PageHeader } from '@/components/patterns/page-header';
import { StatusBadge } from '@/components/patterns/status-badge';
import { Avatar, AvatarFallback } from '@/components/ui/avatar';
import { Button } from '@/components/ui/button';
import { Checkbox } from '@/components/ui/checkbox';
import {
  DropdownMenu,
  DropdownMenuContent,
  DropdownMenuItem,
  DropdownMenuSeparator,
  DropdownMenuTrigger,
} from '@/components/ui/dropdown-menu';
import { Table, TableBody, TableCell, TableHead, TableHeader, TableRow } from '@/components/ui/table';
import { formatDuration, formatNumber, formatRelative } from '@/lib/format';
import { cn } from '@/lib/utils';
import { WorkloadIcon } from '@/components/ui/tech-icon';
import { JOB_TYPE_REGISTRY } from './job-types';
import type { Job, Owner } from './types';
import { EntityRef } from '@/features/references/entity-ref';
import { isOpaqueId } from '@/features/references/reference-kinds';
import { useReferenceName } from '@/features/references/use-reference';

type View = 'all' | 'running' | 'failed' | 'scheduled' | 'agents';

const initialsOf = (name: string) =>
  name
    .split(/\s+/u)
    .slice(0, 2)
    .map((part) => [...part][0] ?? '')
    .join('')
    .toLocaleUpperCase() || '?';

function OwnerCell({ owner, tenantId }: { owner: Owner; tenantId: string }) {
  // Le backend rend l'IDENTIFIANT de l'utilisateur (`initiator`, `owner`) : son nom, s'il est connu.
  const resolved = useReferenceName(tenantId, 'principal', owner.kind === 'user' ? owner.name : undefined);
  if (owner.kind === 'agent') {
    return (
      <div className="flex min-w-0 items-center gap-2">
        <span className="inline-flex size-5 shrink-0 items-center justify-center rounded-full bg-agent-subtle text-agent">
          <SparklesIcon className="size-3" aria-hidden />
        </span>
        <span className="truncate text-foreground">{owner.name}</span>
        <AgentBadge client={owner.client} />
      </div>
    );
  }
  return (
    <div className="flex min-w-0 items-center gap-2">
      <Avatar size="sm" className="size-5">
        <AvatarFallback className="bg-surface-3 text-[9px] font-semibold text-foreground">
          {resolved ? initialsOf(resolved) : isOpaqueId(owner.name) ? '?' : owner.initials}
        </AvatarFallback>
      </Avatar>
      <span className="min-w-0 truncate text-muted-foreground">
        <EntityRef tenantId={tenantId} kind="principal" id={owner.name} />
      </span>
    </div>
  );
}

/**
 * Liste de jobs dense (13 px, lignes de 32 px). Préfigure le pattern ResourceListPage (J3) :
 * vues enregistrées, filtre, sélection, pagination serveur.
 */
export function JobsTable({
  tenantId,
  jobs,
  total,
  project,
  now,
  runHrefFor,
  jobHrefFor,
  newJobHref,
  duplicateHrefFor,
  onRunNow,
  onRefresh,
}: {
  /** Résout les propriétaires (identifiants d'utilisateur) en noms ; absent dans le design lab. */
  tenantId?: string;
  jobs: Job[];
  total: number;
  /** Nom du projet ; absent tant qu'il n'est pas lu (la phrase se dit alors sans lui). */
  project: string | undefined;
  now: Date;
  /**
   * Cible de la colonne « Dernier run » (le run lui-même). `undefined` : le job n'a jamais tourné, la cellule dit
   * « — ». Absent (design lab) : rendu de maquette inchangé.
   */
  runHrefFor?: (job: Job) => string | undefined;
  /**
   * Détail du job : cible du NOM (toujours cliquable, qu'il ait tourné ou non), et de « Voir les runs » et
   * « Modifier » (onglets `runs` et `definition`). Avant le 2026-10-30, le nom menait au DERNIER RUN et n'était
   * pas cliquable sur un job jamais lancé.
   * Présent (application), un geste n'est affiché que s'il a sa cible — aucune entrée inerte.
   * Absent (design lab), rendu de maquette inchangé.
   */
  jobHrefFor?: (job: Job) => string;
  /** « Nouveau job » → l'assistant `jobs/new`. */
  newJobHref?: string;
  /** « Dupliquer » → l'assistant prérempli (`jobs/new?from=<job>`). */
  duplicateHrefFor?: (job: Job) => { to: string; search: Record<string, string> };
  onRunNow?: (job: Job) => void;
  onRefresh?: () => void;
}) {
  const routed = jobHrefFor !== undefined;
  const { t, i18n } = useTranslation();
  const locale = i18n.language;
  const [view, setView] = useState<View>('all');
  const [filter, setFilter] = useState('');

  const counts: Record<View, number> = useMemo(
    () => ({
      all: total,
      running: jobs.filter((j) => j.status === 'running').length,
      failed: jobs.filter((j) => j.status === 'failed').length,
      scheduled: jobs.filter((j) => j.schedule).length,
      agents: jobs.filter((j) => j.owner.kind === 'agent').length,
    }),
    [jobs, total],
  );

  const visible = jobs.filter((job) => {
    if (filter && !job.name.includes(filter.toLowerCase())) return false;
    if (view === 'running') return job.status === 'running';
    if (view === 'failed') return job.status === 'failed';
    if (view === 'scheduled') return Boolean(job.schedule);
    if (view === 'agents') return job.owner.kind === 'agent';
    return true;
  });

  return (
    <div className="flex h-full min-h-0 flex-col">
      <div className="space-y-4 px-6 pt-5 pb-3">
        <PageHeader
          title={t('jobs.title')}
          meta={
            <span className="rounded-full bg-surface-2 px-2 py-0.5 font-mono text-2xs text-muted-foreground">
              {formatNumber(total, locale)}
            </span>
          }
          description={project ? t('jobs.subtitle', { project }) : t('jobs.subtitle', { context: 'unnamed' })}
          actions={
            <>
              <Button
                variant="outline"
                {...(onRefresh ? { onClick: onRefresh } : {})}
                data-testid="jobs-refresh"
              >
                <RefreshCwIcon />
                {t('common.refresh')}
              </Button>
              {newJobHref ? (
                <Button asChild data-testid="jobs-new">
                  <Link to={newJobHref}>
                    <PlusIcon />
                    {t('jobs.new')}
                  </Link>
                </Button>
              ) : (
                !routed && (
                  <Button>
                    <PlusIcon />
                    {t('jobs.new')}
                  </Button>
                )
              )}
            </>
          }
        />

        {/*
          `flex-wrap` + `whitespace-nowrap` : avec le panneau Agents ouvert (⌘J, 400 px), la ligne n'a
          plus la place des onglets ET des filtres. Avant le 2026-10-19, les libellés des onglets se
          cassaient sur trois lignes (« Créés / par un / agent ») et « Propriétaire » sortait du cadre ;
          désormais les filtres passent à la ligne, à droite.
        */}
        <div className="flex flex-wrap items-center gap-x-3 gap-y-2">
          <div
            role="tablist"
            aria-label={t('jobs.title')}
            className="flex items-center gap-1 whitespace-nowrap"
          >
            {(['all', 'running', 'failed', 'scheduled', 'agents'] as const).map((id) => (
              <button
                key={id}
                type="button"
                role="tab"
                aria-selected={view === id}
                onClick={() => setView(id)}
                className={cn(
                  'inline-flex h-7 items-center gap-1.5 rounded-md px-2.5 text-control text-muted-foreground transition-colors hover:bg-surface-2 hover:text-foreground',
                  view === id && 'bg-surface-2 text-foreground shadow-sm',
                  id === 'agents' && 'text-agent-text hover:text-agent-text',
                )}
              >
                {id === 'agents' && <SparklesIcon className="size-3.5" aria-hidden />}
                {t(`jobs.views.${id}`)}
                <span className="font-mono text-2xs text-muted-foreground tabular-nums">{counts[id]}</span>
              </button>
            ))}
          </div>
          <div className="ml-auto flex items-center gap-2">
            <div className="relative">
              <SearchIcon
                className="pointer-events-none absolute top-1/2 left-2.5 size-3.5 -translate-y-1/2 text-muted-foreground"
                aria-hidden
              />
              <input
                value={filter}
                onChange={(event) => setFilter(event.target.value)}
                placeholder={t('jobs.filterPlaceholder')}
                aria-label={t('jobs.filterPlaceholder')}
                className="h-7 w-56 rounded-lg border border-input bg-background pr-2 pl-8 text-xs outline-none placeholder:text-subtle-foreground focus-visible:border-ring focus-visible:ring-3 focus-visible:ring-ring/25"
              />
            </div>
            <Button variant="outline" size="sm">
              <ListFilterIcon />
              {t('jobs.columns.type')}
              <ChevronDownIcon className="text-muted-foreground" />
            </Button>
            <Button variant="outline" size="sm">
              {t('jobs.columns.owner')}
              <ChevronDownIcon className="text-muted-foreground" />
            </Button>
          </div>
        </div>
      </div>

      <div className="min-h-0 flex-1 overflow-auto border-t">
        <Table>
          <TableHeader className="sticky top-0 z-10 bg-surface-1">
            <TableRow className="hover:bg-transparent">
              <TableHead className="w-9 pl-6">
                <Checkbox aria-label={t('common.selectAll')} />
              </TableHead>
              <TableHead>{t('jobs.columns.name')}</TableHead>
              <TableHead>{t('jobs.columns.type')}</TableHead>
              <TableHead>{t('jobs.columns.status')}</TableHead>
              <TableHead>{t('jobs.columns.lastRun')}</TableHead>
              <TableHead className="text-right">{t('jobs.columns.duration')}</TableHead>
              <TableHead>{t('jobs.columns.schedule')}</TableHead>
              <TableHead>{t('jobs.columns.owner')}</TableHead>
              <TableHead className="w-10 pr-6" />
            </TableRow>
          </TableHeader>
          <TableBody>
            {visible.map((job) => {
              const href = jobHrefFor?.(job);
              const runHref = runHrefFor?.(job);
              const neverRun = runHrefFor !== undefined && runHref === undefined;
              return (
                <TableRow key={job.id} className="group">
                  <TableCell className="pl-6">
                    <Checkbox aria-label={t('common.selectRow')} />
                  </TableCell>
                  <TableCell className="max-w-72">
                    <div className="flex items-center gap-2">
                      <WorkloadIcon
                        kind="job"
                        type={job.type}
                        fallback={JOB_TYPE_REGISTRY[job.type].icon}
                        className="size-3.5 text-muted-foreground"
                      />
                      {href ? (
                        <Link
                          to={href}
                          className="truncate font-medium text-foreground hover:text-primary-text hover:underline"
                          data-testid={`job-link-${job.id}`}
                        >
                          {job.name}
                        </Link>
                      ) : (
                        <span className="truncate font-medium text-foreground">{job.name}</span>
                      )}
                    </div>
                  </TableCell>
                  <TableCell className="text-muted-foreground">{t(`jobTypes.${job.type}`)}</TableCell>
                  <TableCell>
                    <StatusBadge status={job.status} />
                  </TableCell>
                  <TableCell>
                    {neverRun ? (
                      <span className="text-muted-foreground">—</span>
                    ) : runHref ? (
                      <Link
                        to={runHref}
                        className="text-muted-foreground hover:text-primary-text hover:underline"
                        data-testid={`last-run-link-${job.id}`}
                      >
                        {formatRelative(new Date(job.lastRunAt), now, locale)}
                        {/* Un run que l'API ne numérote pas (dlt) : pas de « #0 ». */}
                        {job.lastRunNumber > 0 && (
                          <span className="ml-2 font-mono text-2xs">#{job.lastRunNumber}</span>
                        )}
                      </Link>
                    ) : (
                      <>
                        <span className="text-muted-foreground">
                          {formatRelative(new Date(job.lastRunAt), now, locale)}
                        </span>
                        {job.lastRunNumber > 0 && (
                          <span className="ml-2 font-mono text-2xs text-muted-foreground">
                            #{job.lastRunNumber}
                          </span>
                        )}
                      </>
                    )}
                  </TableCell>
                  <TableCell className="text-right font-mono text-xs text-muted-foreground tabular-nums">
                    {job.durationSec === null ? '—' : formatDuration(job.durationSec, locale)}
                  </TableCell>
                  <TableCell>
                    {job.schedule ? (
                      <span className="inline-flex items-center gap-1.5 font-mono text-xs text-muted-foreground">
                        <ClockIcon className="size-3" aria-hidden />
                        {job.schedule}
                      </span>
                    ) : (
                      <span className="text-muted-foreground">{t('common.manual')}</span>
                    )}
                  </TableCell>
                  <TableCell className="max-w-64">
                    <OwnerCell owner={job.owner} tenantId={tenantId ?? ''} />
                  </TableCell>
                  <TableCell className="pr-6 text-right">
                    <DropdownMenu>
                      <DropdownMenuTrigger asChild>
                        <Button
                          variant="ghost"
                          size="icon-xs"
                          className="opacity-60 group-hover:opacity-100"
                          aria-label={t('jobs.rowActions')}
                        >
                          <MoreHorizontalIcon />
                        </Button>
                      </DropdownMenuTrigger>
                      <DropdownMenuContent align="end">
                        <DropdownMenuItem
                          disabled={!onRunNow}
                          onSelect={() => onRunNow?.(job)}
                          data-testid={`run-now-${job.id}`}
                        >
                          {t('jobs.runNow')}
                        </DropdownMenuItem>
                        {routed ? (
                          <>
                            <DropdownMenuItem asChild>
                              <Link to={jobHrefFor(job)} search={{ tab: 'runs' }}>
                                {t('jobs.viewRuns')}
                              </Link>
                            </DropdownMenuItem>
                            <DropdownMenuItem asChild>
                              <Link to={jobHrefFor(job)} search={{ tab: 'definition' }}>
                                {t('jobs.edit')}
                              </Link>
                            </DropdownMenuItem>
                            {duplicateHrefFor && (
                              <DropdownMenuItem asChild data-testid={`duplicate-${job.id}`}>
                                <Link {...duplicateHrefFor(job)}>{t('jobs.duplicate')}</Link>
                              </DropdownMenuItem>
                            )}
                          </>
                        ) : (
                          <>
                            <DropdownMenuItem disabled={!href} {...(href ? { asChild: true } : {})}>
                              {href ? <Link to={href}>{t('jobs.viewRuns')}</Link> : t('jobs.viewRuns')}
                            </DropdownMenuItem>
                            <DropdownMenuItem>{t('jobs.edit')}</DropdownMenuItem>
                            <DropdownMenuItem>{t('jobs.duplicate')}</DropdownMenuItem>
                            <DropdownMenuSeparator />
                            <DropdownMenuItem variant="destructive">{t('common.cancel')}</DropdownMenuItem>
                          </>
                        )}
                      </DropdownMenuContent>
                    </DropdownMenu>
                  </TableCell>
                </TableRow>
              );
            })}
            {visible.length === 0 && (
              <TableRow>
                <TableCell colSpan={9} className="h-24 text-center text-muted-foreground">
                  {t('jobs.empty')}
                </TableCell>
              </TableRow>
            )}
          </TableBody>
        </Table>
      </div>

      <div className="flex h-11 shrink-0 items-center justify-between border-t px-6 text-xs text-muted-foreground">
        <span className="tabular-nums">
          {t('jobs.pagination', { from: 1, to: Math.min(25, total), total: formatNumber(total, locale) })}
        </span>
        <div className="flex items-center gap-1">
          <Button variant="outline" size="icon-xs" disabled aria-label={t('jobs.previousPage')}>
            <ChevronLeftIcon />
          </Button>
          <Button variant="outline" size="icon-xs" aria-label={t('jobs.nextPage')}>
            <ChevronRightIcon />
          </Button>
        </div>
      </div>
    </div>
  );
}
