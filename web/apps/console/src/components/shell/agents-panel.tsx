// SPDX-License-Identifier: Apache-2.0
import { BotIcon, ShieldCheckIcon, SparklesIcon, XIcon } from 'lucide-react';
import { useTranslation } from 'react-i18next';
import { StatusBadge } from '@/components/patterns/status-badge';
import { Button } from '@/components/ui/button';
import { ScrollArea } from '@/components/ui/scroll-area';
import { formatRelative, formatTime } from '@/lib/format';
import { cn } from '@/lib/utils';
import { ConnectAgent } from './connect-agent';
import type { AgentConnection, AgentEvent } from './types';

function SectionTitle({ children, aside }: { children: React.ReactNode; aside?: React.ReactNode }) {
  return (
    <div className="flex items-center justify-between px-4 pt-4 pb-2">
      <h3 className="text-2xs font-medium tracking-wide text-muted-foreground uppercase">{children}</h3>
      {aside}
    </div>
  );
}

/**
 * Panneau Agents (⌘J) : agents connectés via MCP, flux en direct de leurs actions, générateur de config.
 * Signature du positionnement « pilotable par agents IA » : violet réservé à ces éléments.
 */
export function AgentsPanel({
  agents,
  events,
  now,
  mcpUrl,
  mcpTenantId,
  onClose,
}: {
  agents: AgentConnection[];
  events: AgentEvent[];
  now: Date;
  mcpUrl: string;
  /** Tenant de l'URL : il compose l'adresse du connecteur claude.ai (`/t/<tenant>/mcp`). */
  mcpTenantId?: string;
  onClose: () => void;
}) {
  const { t, i18n } = useTranslation();
  const locale = i18n.language;
  return (
    <aside className="flex h-full w-[400px] flex-col border-l bg-surface-1" aria-label={t('agents.title')}>
      <div className="flex h-12 shrink-0 items-center gap-2.5 border-b px-4">
        <span className="inline-flex size-6 items-center justify-center rounded-md bg-agent-subtle text-agent">
          <SparklesIcon className="size-3.5" />
        </span>
        <div className="min-w-0 flex-1">
          <p className="text-sm leading-4 font-medium">{t('agents.title')}</p>
          <p className="truncate text-2xs text-muted-foreground">{t('agents.subtitle')}</p>
        </div>
        <Button variant="ghost" size="icon-sm" onClick={onClose} aria-label={t('common.close')}>
          <XIcon />
        </Button>
      </div>

      {/*
        Radix pose `display: table` (en style en ligne) sur l'enfant du viewport : le contenu prend alors
        la largeur de sa plus longue ligne insécable — la description d'une identité (`truncate`), le
        bloc `claude mcp add` — et non les 400 px du panneau. Mesuré le 2026-10-19 : 770 px, heures du fil
        et fin des textes coupées hors champ. `block` rend la largeur au panneau (ellipses et défilement
        horizontal du bloc de code retrouvés) ; `!` l'emporte sur le style en ligne.
      */}
      <ScrollArea className="min-h-0 flex-1 [&_[data-slot=scroll-area-viewport]>div]:block!">
        <SectionTitle>{t('agents.connectedSection')}</SectionTitle>
        <ul className="space-y-1.5 px-3">
          {agents.map((agent) => (
            <li
              key={agent.id}
              className="group flex items-start gap-3 rounded-lg border bg-background px-3 py-2.5"
            >
              <span className="relative mt-0.5 inline-flex size-7 shrink-0 items-center justify-center rounded-md bg-agent-subtle text-agent">
                <BotIcon className="size-4" />
                <span
                  className={cn(
                    'absolute -right-0.5 -bottom-0.5 size-2.5 rounded-full border-2 border-background',
                    agent.online ? 'bg-success' : 'bg-muted-foreground',
                  )}
                  aria-hidden
                />
              </span>
              <div className="min-w-0 flex-1">
                <div className="flex items-center gap-2">
                  <p className="truncate text-sm font-medium">{agent.name}</p>
                  <span className="font-mono text-2xs text-muted-foreground">{agent.client}</span>
                </div>
                <p className="truncate text-xs text-muted-foreground">
                  {agent.owner} ·{' '}
                  {t('agents.lastSeen', { time: formatRelative(new Date(agent.lastSeenAt), now, locale) })}
                </p>
                <div className="mt-1.5 flex items-center gap-1.5">
                  {agent.scopes.map((scope) => (
                    <span
                      key={scope}
                      className="inline-flex h-4 items-center rounded-full border px-1.5 text-2xs text-muted-foreground"
                    >
                      {scope === 'read' ? t('agents.scopeRead') : t('agents.scopeWrite')}
                    </span>
                  ))}
                  <span className="ml-auto font-mono text-2xs text-muted-foreground">{agent.tokenHint}</span>
                </div>
              </div>
            </li>
          ))}
        </ul>

        <SectionTitle
          aside={
            <span className="inline-flex items-center gap-1.5 text-2xs font-medium text-agent-text">
              <span className="relative inline-flex size-1.5 rounded-full bg-agent" aria-hidden>
                <span className="absolute inset-0 animate-pulse-dot rounded-full bg-agent motion-reduce:hidden" />
              </span>
              {t('agents.live')}
            </span>
          }
        >
          {t('agents.feedSection')}
        </SectionTitle>
        <ol className="relative mx-4 border-l border-border">
          {events.map((event) => (
            <li key={event.id} className="relative py-2 pl-4">
              <span
                className="absolute top-3.5 -left-[4.5px] size-2 rounded-full border-2 border-surface-1 bg-agent"
                aria-hidden
              />
              <div className="flex items-baseline gap-2">
                <p className="min-w-0 flex-1 text-xs leading-5 text-muted-foreground">
                  <span className="font-medium text-agent-text">{event.agent}</span>{' '}
                  {t(`agents.tools.${event.tool}`)}{' '}
                  <span className="font-mono text-foreground">{event.target}</span>
                </p>
                <time className="shrink-0 font-mono text-2xs text-muted-foreground tabular-nums">
                  {formatTime(new Date(event.at), locale)}
                </time>
              </div>
              <div className="mt-1 flex items-center gap-1.5">
                <span className="inline-flex h-4 items-center rounded-sm bg-surface-2 px-1 font-mono text-2xs text-muted-foreground">
                  {event.tool}
                </span>
                {event.status && <StatusBadge status={event.status} className="h-4 px-1.5" />}
              </div>
            </li>
          ))}
        </ol>

        <SectionTitle>{t('agents.connectSection')}</SectionTitle>
        <div className="space-y-3 px-4 pb-5">
          <ConnectAgent mcpUrl={mcpUrl} {...(mcpTenantId ? { tenantId: mcpTenantId } : {})} />
          <p className="flex items-start gap-2 rounded-lg bg-agent-subtle px-3 py-2 text-xs leading-5 text-agent-text">
            <ShieldCheckIcon className="mt-0.5 size-3.5 shrink-0" aria-hidden />
            {t('agents.connect.permissions')}
          </p>
        </div>
      </ScrollArea>
    </aside>
  );
}
