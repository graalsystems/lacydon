// SPDX-License-Identifier: Apache-2.0
import { Link } from '@tanstack/react-router';
import {
  ArrowDownToLineIcon,
  ArrowUpFromLineIcon,
  ArrowUpRightIcon,
  ChevronDownIcon,
  DatabaseIcon,
} from 'lucide-react';
import { useId, useMemo, useState, type ReactNode } from 'react';
import { useTranslation } from 'react-i18next';
import { WorkloadIcon } from '@/components/ui/tech-icon';
import { Tooltip, TooltipContent, TooltipTrigger } from '@/components/ui/tooltip';
import { connectionHref } from '@/features/data/connections/connection-href';
import { bindingSeparator } from '@/features/jobs/connection-bindings';
import { shortId } from '@/features/references/reference-kinds';
import { cn } from '@/lib/utils';
import { GraphIoContext, useGraphIo, type GraphIoValue } from './io-highlight';
import { pillLabel, rowLabels, visiblePills, type DataConnection, type IoPill, type StepIo } from './step-io';

/** Le contexte de la mise en évidence (`io-highlight.ts`), posé par le résumé et l'éditeur. */
export function GraphIoProvider({ value, children }: { value: GraphIoValue; children: ReactNode }) {
  return <GraphIoContext.Provider value={value}>{children}</GraphIoContext.Provider>;
}

/** Les rangées `↓` sources et `↑` destinations d'une carte : hauteur FIXE (`IO_ROW_HEIGHT`). */
export function StepIoRows({ io }: { io: StepIo }) {
  const { t } = useTranslation();
  const rows = [
    {
      role: 'source' as const,
      pills: io.sources,
      Icon: ArrowDownToLineIcon,
      label: t('connectionBindings.graph.sources'),
    },
    {
      role: 'destination' as const,
      pills: io.destinations,
      Icon: ArrowUpFromLineIcon,
      label: t('connectionBindings.graph.destinations'),
    },
  ].filter((row) => row.pills.length > 0);
  if (rows.length === 0) return null;
  return (
    <div className="border-t px-3 py-1" data-testid="step-io">
      {rows.map(({ role, pills, Icon, label }) => (
        <div
          key={role}
          className="flex h-6 min-w-0 items-center gap-1"
          role="group"
          aria-label={label}
          data-testid={`step-io-${role}`}
        >
          <Icon className="size-3.5 shrink-0 text-muted-foreground" aria-hidden />
          <PillRow pills={pills} />
        </div>
      ))}
    </div>
  );
}

function PillRow({ pills }: { pills: IoPill[] }) {
  const { t } = useTranslation();
  const graph = useGraphIo();
  const { shown, more } = visiblePills(pills);
  const labels = graph ? rowLabels(shown.map((pill) => pillLabel(pill, graph.commonPrefix, shortId))) : [];
  const names = more.map((pill) => pill.name ?? shortId(pill.connectionId)).join(', ');
  return (
    <>
      {shown.map((pill, index) => (
        <Pill key={pill.connectionId} pill={pill} label={labels[index]!} />
      ))}
      {more.length > 0 && (
        <Tooltip>
          <TooltipTrigger asChild>
            <button
              type="button"
              className={cn(
                'nodrag nopan inline-flex h-5 shrink-0 cursor-default items-center rounded-md border px-1.5 font-mono text-xs text-muted-foreground focus-visible:ring-2 focus-visible:ring-ring focus-visible:outline-none',
                graph?.active &&
                  more.some((pill) => pill.connectionId === graph.active) &&
                  'border-signal-text text-signal-text',
              )}
              aria-label={t('connectionBindings.graph.moreHint', { count: more.length, names })}
              data-testid="io-pill-more"
            >
              {t('connectionBindings.graph.more', { count: more.length })}
            </button>
          </TooltipTrigger>
          <TooltipContent>
            {t('connectionBindings.graph.moreHint', { count: more.length, names })}
          </TooltipContent>
        </Tooltip>
      )}
    </>
  );
}

function Pill({ pill, label }: { pill: IoPill; label: string }) {
  const { t } = useTranslation();
  const graph = useGraphIo();
  if (!graph) return null;
  const name = pill.name ?? shortId(pill.connectionId);
  const role = t(`connectionBindings.roles.${pill.role}`);
  const prefix = pill.prefixes.join(', ');
  const variables = pill.prefixes.map((item) => `${item}${bindingSeparator(item)}*`).join(', ');
  const active = graph.active === pill.connectionId;
  const enter = () => graph.setHovered(pill.connectionId);
  const leave = () => graph.setHovered(null);
  return (
    <Tooltip>
      <TooltipTrigger asChild>
        <Link
          to={connectionHref.connection(graph.tenantId, graph.projectId, pill.connectionId)}
          draggable={false}
          {...(graph.newTab ? { target: '_blank', rel: 'noopener noreferrer' } : {})}
          onClick={(event) => event.stopPropagation()}
          onMouseEnter={enter}
          onMouseLeave={leave}
          onFocus={enter}
          onBlur={leave}
          className={cn(
            'nodrag nopan inline-flex h-5 min-w-0 items-center gap-1 rounded-md border bg-surface-2 px-1.5 text-xs text-foreground hover:border-signal-text focus-visible:ring-2 focus-visible:ring-ring focus-visible:outline-none',
            active && 'border-signal-text bg-signal/15 text-signal-text',
          )}
          aria-label={t('connectionBindings.graph.pill', { name, role, prefix })}
          data-testid={`io-pill-${pill.role}-${pill.connectionId}`}
          data-connection={pill.connectionId}
          data-active={active || undefined}
        >
          <WorkloadIcon kind="connection" type={pill.type} className="size-3 shrink-0" />
          <span className="truncate" data-testid="io-pill-label">
            {label}
          </span>
        </Link>
      </TooltipTrigger>
      <TooltipContent className="flex-col items-start gap-0.5" data-testid="io-pill-tooltip">
        <span className="font-mono">{name}</span>
        {pill.type && (
          <span>
            {t('connectionBindings.graph.tooltipType', {
              type: t(`connections.types.${pill.type}`, { defaultValue: pill.type }),
            })}
          </span>
        )}
        <span>{t('connectionBindings.graph.tooltipRole', { role })}</span>
        {variables && (
          <span className="font-mono">{t('connectionBindings.graph.tooltipPrefix', { variables })}</span>
        )}
      </TooltipContent>
    </Tooltip>
  );
}

/**
 * Le panneau « Données (n) » de la barre du graphe, replié par défaut : les connexions du workflow, avec le
 * nombre d'étapes qui les lisent et qui les écrivent. Cliquer une connexion la met en évidence (et la relâche) ;
 * le lien ↗ ouvre sa page (règle 21 : un nom et un lien).
 */
export function DataPanel({ connections }: { connections: readonly DataConnection[] }) {
  const { t } = useTranslation();
  const graph = useGraphIo();
  const [open, setOpen] = useState(false);
  const listId = useId();
  const sorted = useMemo(
    () => [...connections].sort((a, b) => (a.name ?? a.connectionId).localeCompare(b.name ?? b.connectionId)),
    [connections],
  );
  if (!graph || connections.length === 0) return null;
  return (
    <div
      className={cn('max-w-[80vw] rounded-lg border bg-surface-1 text-left shadow-sm', open && 'w-72')}
      data-testid="workflow-graph-data"
    >
      <button
        type="button"
        className="nodrag nopan flex w-full items-center gap-2 rounded-lg px-3 py-1.5 text-control text-foreground hover:bg-surface-2 focus-visible:ring-2 focus-visible:ring-ring focus-visible:outline-none"
        aria-expanded={open}
        aria-controls={listId}
        title={t('connectionBindings.graph.dataHint')}
        onClick={() => setOpen((value) => !value)}
        data-testid="workflow-graph-data-toggle"
      >
        <DatabaseIcon className="size-3.5 text-muted-foreground" aria-hidden />
        <span className="flex-1 whitespace-nowrap">
          {t('connectionBindings.graph.data', { count: connections.length })}
        </span>
        <ChevronDownIcon
          className={cn('size-3.5 text-muted-foreground transition-transform', open && 'rotate-180')}
          aria-hidden
        />
      </button>
      {open && (
        <ul
          id={listId}
          className="nowheel max-h-72 space-y-0.5 overflow-y-auto border-t p-1"
          aria-label={t('connectionBindings.graph.dataList')}
        >
          {sorted.map((connection) => {
            const name = connection.name ?? shortId(connection.connectionId);
            const pressed = graph.pinned === connection.connectionId;
            const active = graph.active === connection.connectionId;
            return (
              <li
                key={connection.connectionId}
                className={cn('flex items-center gap-1 rounded-md', active && 'bg-signal/15')}
                data-testid={`workflow-graph-data-${connection.connectionId}`}
              >
                <button
                  type="button"
                  className="nodrag nopan flex min-w-0 flex-1 flex-col items-start gap-0.5 rounded-md px-2 py-1 text-left hover:bg-surface-2 focus-visible:ring-2 focus-visible:ring-ring focus-visible:outline-none"
                  aria-pressed={pressed}
                  aria-label={t('connectionBindings.graph.highlight', { name })}
                  onClick={() => graph.togglePinned(connection.connectionId)}
                  onMouseEnter={() => graph.setHovered(connection.connectionId)}
                  onMouseLeave={() => graph.setHovered(null)}
                >
                  <span className="flex w-full min-w-0 items-center gap-1.5">
                    <WorkloadIcon
                      kind="connection"
                      type={connection.type}
                      className="size-3.5 shrink-0 text-muted-foreground"
                    />
                    <span
                      className={cn(
                        'truncate font-mono text-xs',
                        pressed ? 'text-signal-text' : 'text-foreground',
                      )}
                      title={name}
                    >
                      {name}
                    </span>
                  </span>
                  <span className="flex gap-2 text-2xs text-muted-foreground">
                    <span className="inline-flex items-center gap-0.5" data-testid="data-reads">
                      <ArrowDownToLineIcon className="size-3" aria-hidden />
                      {t('connectionBindings.graph.reads', { count: connection.readers.length })}
                    </span>
                    <span className="inline-flex items-center gap-0.5" data-testid="data-writes">
                      <ArrowUpFromLineIcon className="size-3" aria-hidden />
                      {t('connectionBindings.graph.writes', { count: connection.writers.length })}
                    </span>
                  </span>
                </button>
                <Link
                  to={connectionHref.connection(graph.tenantId, graph.projectId, connection.connectionId)}
                  {...(graph.newTab ? { target: '_blank', rel: 'noopener noreferrer' } : {})}
                  className="nodrag nopan inline-flex size-6 shrink-0 items-center justify-center rounded-md text-muted-foreground hover:bg-surface-2 hover:text-signal-text focus-visible:ring-2 focus-visible:ring-ring focus-visible:outline-none"
                  aria-label={t('connectionBindings.graph.open', { name })}
                  title={t('connectionBindings.graph.open', { name })}
                >
                  <ArrowUpRightIcon className="size-3.5" aria-hidden />
                </Link>
              </li>
            );
          })}
        </ul>
      )}
    </div>
  );
}
