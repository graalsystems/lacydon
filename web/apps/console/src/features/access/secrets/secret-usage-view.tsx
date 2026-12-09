// SPDX-License-Identifier: Apache-2.0
import { PlayIcon, PlugIcon } from 'lucide-react';
import { useTranslation } from 'react-i18next';
import { Skeleton } from '@/components/ui/skeleton';
import { connectionHref } from '@/features/data/connections/connection-href';
import { EntityRefView } from '@/features/references/entity-ref';
import { cn } from '@/lib/utils';
import type { SecretUsage, SecretUsageState } from './secret-usage';

/** Destinations d'un secret (labels `lowcode-host`, `lowcode-api-host`), en chasse fixe. */
export function SecretDestinations({ hosts }: { hosts: string[] }) {
  if (hosts.length === 0) return <span className="text-muted-foreground">—</span>;
  return (
    <span className="inline-flex flex-col gap-0.5">
      {hosts.map((host) => (
        <span key={host} className="font-mono text-xs text-foreground">
          {host}
        </span>
      ))}
    </span>
  );
}

type UsageEntry = { kind: 'job' | 'connection'; id: string; name: string; href: string | undefined };

function entriesOf(tenantId: string, usage: SecretUsage): UsageEntry[] {
  const jobs = usage.jobs.map((job): UsageEntry => ({
    kind: 'job',
    id: job.id ?? '',
    name: job.name ?? job.id ?? '—',
    href: job.id && job.project_id ? `/${tenantId}/projects/${job.project_id}/jobs/${job.id}` : undefined,
  }));
  const connections = usage.connections.map((connection): UsageEntry => ({
    kind: 'connection',
    id: connection.id ?? '',
    name: connection.name ?? connection.id ?? '—',
    href:
      connection.id && connection.project_id
        ? connectionHref.connection(tenantId, connection.project_id, connection.id)
        : undefined,
  }));
  return [...jobs, ...connections];
}

/**
 * « Utilisé par » : les jobs (`Job.secrets`) et les connexions (`secret_id`) qui nomment ce secret, chacun
 * par son NOM et un lien vers sa page (règle 21). `limit` : au-delà, « +N » ; sans limite (détail), tout.
 */
export function SecretUsageList({
  tenantId,
  usage,
  state,
  limit,
  testId,
}: {
  tenantId: string;
  usage: SecretUsage;
  state: Pick<SecretUsageState, 'isPending' | 'incomplete'>;
  limit?: number;
  testId?: string;
}) {
  const { t } = useTranslation();
  if (state.isPending) return <Skeleton className="h-4 w-24" />;
  const entries = entriesOf(tenantId, usage);
  const shown = limit === undefined ? entries : entries.slice(0, limit);
  const more = entries.length - shown.length;
  return (
    <span
      className={cn(
        'inline-flex flex-wrap items-center gap-x-2 gap-y-1',
        limit === undefined && 'flex-col items-start',
      )}
      data-testid={testId}
      data-usage-count={entries.length}
    >
      {entries.length === 0 && (
        <span className="text-muted-foreground">
          {state.incomplete ? t('secretUsage.unknown') : t('secretUsage.none')}
        </span>
      )}
      {shown.map((entry) => {
        const Icon = entry.kind === 'job' ? PlayIcon : PlugIcon;
        return (
          <span
            key={`${entry.kind}-${entry.id}`}
            className="inline-flex min-w-0 items-center gap-1 text-xs"
            data-usage-kind={entry.kind}
          >
            <Icon className="size-3 shrink-0 text-muted-foreground" aria-hidden />
            <span className="sr-only">{t(`secretUsage.kinds.${entry.kind}`)}</span>
            <EntityRefView
              reference={{ status: 'found', id: entry.id, name: entry.name, href: entry.href }}
              kind={entry.kind}
              className="truncate"
            />
          </span>
        );
      })}
      {more > 0 && (
        <span className="text-xs text-muted-foreground">{t('secretUsage.more', { count: more })}</span>
      )}
      {entries.length > 0 && state.incomplete && (
        <span className="text-2xs text-muted-foreground">{t('secretUsage.partial')}</span>
      )}
    </span>
  );
}
