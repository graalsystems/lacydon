// SPDX-License-Identifier: Apache-2.0
import { useQuery } from '@tanstack/react-query';
import { RefreshCwIcon } from 'lucide-react';
import { useTranslation } from 'react-i18next';
import type { ContractAuditLog } from '@/api/contract';
import { auditLogsQuery, identitiesQuery } from '@/api/queries';
import { AgentBadge, asPage, ResourceListPage, type ListColumn } from '@/components/patterns';
import { Badge } from '@/components/ui/badge';
import { Button } from '@/components/ui/button';
import { formatRelative } from '@/lib/format';

/**
 * Audit. Brief : `docs/porting/vague-2/securite-audit.md`. **Acte 7b (repli de la décision 10.7).**
 * `GET /auditlogs` est RÉEL sur graal-api (mesuré : 11 connexions `type: 'login'` de
 * `platform-admin`, avec `ip` et `created`) — ce n'est pas un stub, on le porte.
 *
 * Le schéma `AuditLog` ne porte que des connexions (`type`, `ip`, `location`, `user`,
 * `created`) : pas d'action ni de ressource. L'écran le dit (`scopeNote`) plutôt que de laisser
 * croire qu'il journalise les gestes des agents. Une identité machine (agent) est reconnue par
 * son nom ou son identifiant dans `GET /identities`.
 */
const AUDIT_TYPES = ['login', 'logout', 'login_error'] as const;
type AuditType = (typeof AUDIT_TYPES)[number];
const asAuditType = (value: unknown): AuditType | undefined => AUDIT_TYPES.find((type) => type === value);
const TYPE_VARIANT: Record<AuditType, 'success' | 'secondary' | 'destructive'> = {
  login: 'success',
  logout: 'secondary',
  login_error: 'destructive',
};

export function AuditPage({ tenantId }: { tenantId: string }) {
  const { t, i18n } = useTranslation();
  const logs = useQuery(auditLogsQuery(tenantId));
  const identities = useQuery(identitiesQuery(tenantId));
  const now = new Date();
  const agentIds = new Set((identities.data ?? []).map((identity) => identity.id));
  const agentNames = new Set((identities.data ?? []).map((identity) => identity.name));
  const isAgent = (entry: ContractAuditLog) =>
    agentIds.has(entry.user?.id) || agentNames.has(entry.user?.username);
  const userName = (entry: ContractAuditLog) => {
    const full = [entry.user?.firstname, entry.user?.lastname]
      .filter((part): part is string => typeof part === 'string' && part.trim().length > 0)
      .join(' ');
    return full || entry.user?.username || entry.user?.id || '—';
  };
  const absolute = new Intl.DateTimeFormat(i18n.language, { dateStyle: 'medium', timeStyle: 'short' });

  const columns: ListColumn<ContractAuditLog>[] = [
    {
      id: 'when',
      header: t('security.audit.columns.when'),
      className: 'whitespace-nowrap',
      sortValue: (entry) => entry.created ?? '',
      cell: (entry) =>
        entry.created ? (
          <span className="inline-flex flex-col">
            <span className="text-foreground">{absolute.format(new Date(entry.created))}</span>
            <span className="text-2xs text-muted-foreground">
              {formatRelative(new Date(entry.created), now, i18n.language)}
            </span>
          </span>
        ) : (
          '—'
        ),
    },
    {
      id: 'type',
      header: t('security.audit.columns.type'),
      sortValue: (entry) => entry.type ?? '',
      cell: (entry) => {
        const type = asAuditType(entry.type);
        return (
          <Badge variant={type ? TYPE_VARIANT[type] : 'secondary'} data-audit-type={entry.type ?? ''}>
            {type ? t(`security.audit.types.${type}`) : (entry.type ?? '—')}
          </Badge>
        );
      },
    },
    {
      id: 'user',
      header: t('security.audit.columns.user'),
      sortValue: (entry) => userName(entry),
      cell: (entry) => (
        <span
          className="inline-flex min-w-0 items-center gap-2"
          data-audit-agent={isAgent(entry) ? 'true' : 'false'}
        >
          <span className="min-w-0">
            <span className="block truncate font-medium text-foreground">{userName(entry)}</span>
            {entry.user?.email && (
              <span className="block truncate text-2xs text-muted-foreground">{entry.user.email}</span>
            )}
          </span>
          {isAgent(entry) && <AgentBadge client="mcp" />}
        </span>
      ),
    },
    {
      id: 'ip',
      header: t('security.audit.columns.ip'),
      sortValue: (entry) => entry.ip ?? '',
      cell: (entry) => <span className="font-mono text-xs text-muted-foreground">{entry.ip ?? '—'}</span>,
    },
    {
      id: 'location',
      header: t('security.audit.columns.location'),
      cell: (entry) => (
        <span className="text-muted-foreground">
          {entry.location
            ? [entry.location.city, entry.location.country].filter(Boolean).join(', ') || '—'
            : '—'}
        </span>
      ),
    },
  ];

  return (
    <ResourceListPage<ContractAuditLog>
      title={t('security.audit.title')}
      description={t('security.audit.subtitle', { tenant: tenantId })}
      meta={<p className="max-w-2xl text-2xs text-muted-foreground">{t('security.audit.scopeNote')}</p>}
      state={{ isPending: logs.isPending, error: logs.error, data: asPage(logs.data) }}
      columns={columns}
      // Aucun identifiant sur `AuditLog` : la clé est la combinaison des champs.
      rowKey={(entry) =>
        `${entry.created ?? ''}|${entry.user?.id ?? ''}|${entry.ip ?? ''}|${entry.type ?? ''}`
      }
      search={{
        placeholder: t('security.audit.searchPlaceholder'),
        text: (entry) =>
          `${userName(entry)} ${entry.user?.email ?? ''} ${entry.user?.username ?? ''} ${entry.ip ?? ''}`,
      }}
      filters={[
        {
          id: 'type',
          label: t('security.audit.filters.type'),
          options: AUDIT_TYPES.map((type) => ({ value: type, label: t(`security.audit.types.${type}`) })),
          match: (entry, value) => entry.type === value,
        },
        {
          id: 'kind',
          label: t('security.audit.filters.kind'),
          options: [
            { value: 'user', label: t('security.assignments.principalTypes.user') },
            { value: 'identity', label: t('security.assignments.principalTypes.identity') },
          ],
          match: (entry, value) => (isAgent(entry) ? 'identity' : 'user') === value,
        },
      ]}
      defaultSort={{ columnId: 'when', direction: 'desc' }}
      pagination={{ mode: 'client', size: 25 }}
      secondaryActions={
        // Le `onRefresh()` du legacy était vide : ici il recharge vraiment.
        <Button variant="outline" size="sm" onClick={() => void logs.refetch()} data-testid="audit-refresh">
          <RefreshCwIcon />
          {t('common.refresh')}
        </Button>
      }
      empty={{ title: t('security.audit.empty.title'), description: t('security.audit.empty.description') }}
      testId="audit-list"
    />
  );
}
