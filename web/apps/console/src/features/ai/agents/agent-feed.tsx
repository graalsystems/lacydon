// SPDX-License-Identifier: Apache-2.0
import { RadioIcon } from 'lucide-react';
import { useTranslation } from 'react-i18next';
import { classifyError, errorDetail, ResourceState } from '@/components/patterns';
import { Badge } from '@/components/ui/badge';
import { formatTime } from '@/lib/format';
import { cn } from '@/lib/utils';
import { principalName, type AgentEvent, type AgentOutcome, type AgentSummary } from './agents-api';
import { useAgentFeed, type FeedMode } from './use-agent-feed';

export const OUTCOME_VARIANT: Record<AgentOutcome, 'success' | 'destructive' | 'scheduled' | 'info'> = {
  allowed: 'success',
  denied: 'destructive',
  approval_required: 'scheduled',
  approved_replay: 'info',
};

function ModeIndicator({ mode }: { mode: FeedMode }) {
  const { t } = useTranslation();
  return (
    <span
      className={cn(
        'inline-flex items-center gap-1.5 text-2xs font-medium',
        mode === 'live' ? 'text-agent-text' : 'text-muted-foreground',
      )}
      data-testid="agent-feed-mode"
      data-mode={mode}
      role="status"
    >
      <span
        className={cn(
          'relative inline-flex size-1.5 rounded-full',
          mode === 'live' ? 'bg-agent' : 'bg-muted-foreground',
        )}
        aria-hidden
      >
        {mode === 'live' && (
          <span className="absolute inset-0 animate-pulse-dot rounded-full bg-agent motion-reduce:hidden" />
        )}
      </span>
      {t(`ai.agents.feed.mode.${mode}`)}
    </span>
  );
}

/** Une ligne du fil : heure, agent, méthode et chemin, opération, issue de la gouvernance. */
export function AgentEventRow({
  event,
  agents,
}: {
  event: AgentEvent;
  agents: readonly AgentSummary[] | undefined;
}) {
  const { t, i18n } = useTranslation();
  const outcome = event.outcome ?? 'allowed';
  return (
    <li className="relative py-2 pl-4" data-testid="agent-event" data-outcome={outcome}>
      <span
        className="absolute top-3.5 -left-[4.5px] size-2 rounded-full border-2 border-background bg-agent"
        aria-hidden
      />
      <div className="flex flex-wrap items-baseline gap-x-2 gap-y-1">
        <time className="font-mono text-2xs text-muted-foreground tabular-nums">
          {event.created ? formatTime(new Date(event.created), i18n.language) : '—'}
        </time>
        <span className="text-xs font-medium text-agent-text">
          {principalName(agents, event.principal_id)}
        </span>
        <span className="font-mono text-xs text-foreground">
          {event.method ?? ''} {event.path ?? ''}
        </span>
        <Badge variant={OUTCOME_VARIANT[outcome]} className="h-4 px-1.5">
          {t(`ai.agents.outcomes.${outcome}`)}
        </Badge>
        {event.status !== undefined && (
          <span className="font-mono text-2xs text-muted-foreground">{event.status}</span>
        )}
      </div>
      <div className="mt-0.5 flex flex-wrap items-center gap-x-2 text-2xs text-muted-foreground">
        {event.operation_id && <span className="font-mono">{event.operation_id}</span>}
        {event.reason && <span>{event.reason}</span>}
      </div>
    </li>
  );
}

/**
 * Fil d'activité EN DIRECT des agents d'un projet (SSE `GET /agent-activity/stream`, repli sur la
 * liste interrogée toutes les 5 s, `use-agent-feed.ts`). Un fil n'est pas un tableau : liste
 * chronologique, états des patterns.
 */
export function AgentFeed({
  tenantId,
  projectId,
  agents,
}: {
  tenantId: string;
  projectId: string;
  agents: readonly AgentSummary[] | undefined;
}) {
  const { t } = useTranslation();
  const { mode, events, list } = useAgentFeed(tenantId, projectId);
  return (
    <section className="space-y-2 px-6 pb-6" aria-label={t('ai.agents.feed.title')} data-testid="agent-feed">
      <div className="flex items-center justify-between gap-3 border-t pt-4">
        <div className="space-y-0.5">
          <h2 className="inline-flex items-center gap-2 text-sm font-medium text-foreground">
            <RadioIcon className="size-4 text-agent" aria-hidden />
            {t('ai.agents.feed.title')}
          </h2>
          <p className="text-2xs text-muted-foreground">{t('ai.agents.feed.subtitle')}</p>
        </div>
        <ModeIndicator mode={mode} />
      </div>
      {list.isPending && events.length === 0 ? (
        <ResourceState kind="loading" rows={3} />
      ) : list.error && events.length === 0 ? (
        <ResourceState kind={classifyError(list.error)} detail={errorDetail(list.error)} error={list.error} />
      ) : events.length === 0 ? (
        <ResourceState
          kind="empty"
          title={t('ai.agents.feed.empty.title')}
          description={t('ai.agents.feed.empty.description')}
        />
      ) : (
        <ol className="relative ml-1 border-l border-border" data-testid="agent-feed-events">
          {events.map((event) => (
            <AgentEventRow key={event.id ?? `${event.created}-${event.path}`} event={event} agents={agents} />
          ))}
        </ol>
      )}
    </section>
  );
}
