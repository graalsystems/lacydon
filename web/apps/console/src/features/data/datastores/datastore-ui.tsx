// SPDX-License-Identifier: Apache-2.0
import { NetworkIcon, ScanSearchIcon, SparklesIcon, type LucideIcon } from 'lucide-react';
import { useTranslation } from 'react-i18next';
import { Badge } from '@/components/ui/badge';
import { formatBytes } from '@/lib/instance-type-format';
import { cn } from '@/lib/utils';
import { isDataStoreEngine, type DataStoreFamily } from './datastore-api';
import { datastoreStatus, FAMILY_OF, formatResources, type Footprint } from './datastore-model';

const TONE = {
  running: 'success',
  starting: 'info',
  degraded: 'warning',
  stopped: 'secondary',
  failed: 'destructive',
  unknown: 'secondary',
} as const;

/** Badge d'état d'un magasin (`running`, `starting`, `degraded`, `stopped`, `failed`, `unknown`). */
export function DataStoreStatusBadge({ status }: { status: string | undefined }) {
  const { t } = useTranslation();
  const known = datastoreStatus(status);
  return (
    <Badge variant={TONE[known]} data-status={status ?? ''}>
      {t(`datastores.statuses.${known}`)}
    </Badge>
  );
}

/** Une icône par famille (aucun logo de marque : `tech-icon.tsx` est un fichier à propriétaire unique). */
const FAMILY_ICONS: Record<DataStoreFamily, LucideIcon> = {
  graph: NetworkIcon,
  vector: SparklesIcon,
  search: ScanSearchIcon,
};

export function EngineIcon({ engine, className }: { engine: string | undefined; className?: string }) {
  const Icon = isDataStoreEngine(engine) ? FAMILY_ICONS[FAMILY_OF[engine]] : NetworkIcon;
  return <Icon className={cn('size-3.5 shrink-0', className)} aria-hidden />;
}

/** « Neo4j » + famille, tels quels : les noms de moteur ne se traduisent pas. */
export function EngineLabel({ engine }: { engine: string | undefined }) {
  const { t } = useTranslation();
  return (
    <span className="inline-flex items-center gap-2 whitespace-nowrap">
      <EngineIcon engine={engine} className="text-muted-foreground" />
      {isDataStoreEngine(engine) ? t(`datastores.engines.${engine}`) : (engine ?? '—')}
    </span>
  );
}

/**
 * Le coût d'un magasin AVANT création (ADR 0120, « Conséquences ») : chaque réplique compte un type
 * d'instance dans les quotas des runs (`runs.cpu.max`, `runs.memory.max`) — comme les entrepôts gérés,
 * on montre le gabarit (vCPU, mémoire), multiplié par le nombre de réplicas, et le volume total.
 */
export function FootprintPanel({
  footprint,
  instanceType,
  storageSize,
  testId = 'datastore-cost',
}: {
  footprint: Footprint;
  instanceType: string;
  storageSize: string;
  testId?: string;
}) {
  const { t, i18n } = useTranslation();
  const perReplica = formatResources(footprint.perReplica, i18n.language);
  const total = formatResources(footprint.total, i18n.language);
  return (
    <section
      className="space-y-1.5 rounded-lg border bg-surface-1 px-3 py-2.5 text-control"
      aria-labelledby={`${testId}-title`}
      data-testid={testId}
    >
      <h3 id={`${testId}-title`} className="text-caption text-muted-foreground uppercase">
        {t('datastores.cost.title')}
      </h3>
      <p className="text-foreground">
        {perReplica
          ? t('datastores.cost.formula', {
              count: footprint.replicas,
              instanceType,
              perReplica,
              total,
            })
          : t('datastores.cost.unknownInstance', { count: footprint.replicas, instanceType })}
      </p>
      {footprint.total.storage !== undefined && (
        <p className="text-muted-foreground">
          {t('datastores.cost.storage', {
            count: footprint.replicas,
            storageSize,
            total: formatBytes(footprint.total.storage, i18n.language),
          })}
        </p>
      )}
      <p className="text-2xs text-muted-foreground">{t('datastores.cost.quota')}</p>
    </section>
  );
}
