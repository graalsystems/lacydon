// SPDX-License-Identifier: Apache-2.0
import { useQuery } from '@tanstack/react-query';
import { TriangleAlertIcon } from 'lucide-react';
import { useTranslation } from 'react-i18next';
import { asPage, ResourceListPage, type ListColumn } from '@/components/patterns';
import { Badge } from '@/components/ui/badge';
import { connectionHref } from '@/features/data/connections/connection-href';
import { EntityRef, EntityRefView } from '@/features/references/entity-ref';
import {
  egressFlowsQuery,
  type ConnectionEgressFlow,
  type EgressDestination,
  type EgressJobUse,
} from './firewall-api';
import { destinationText, egressSearchText } from './egress-model';

/**
 * « Flux sortants autorisés par les connexions » (2026-11-06) : une ligne par connexion du locataire, tous
 * projets que l'appelant lit. LECTURE SEULE — ce ne sont pas des règles du pare-feu : la NetworkPolicy d'un
 * run ouvre ces destinations quand son job cite (`options.connections`) ou lie (`options.connection_bindings`)
 * la connexion. Noms et liens par `EntityRef` (règle 21) : la connexion et le job arrivent NOMMÉS dans la
 * réponse (aucune requête de plus), le projet se résout par la liste des projets (une requête).
 */
const enc = encodeURIComponent;

function Destinations({ flow }: { flow: ConnectionEgressFlow }) {
  const { t } = useTranslation();
  const id = flow.connection_id ?? '';
  if (flow.refused)
    return (
      <span
        className="inline-flex items-start gap-1.5 text-warning-text"
        data-testid={`egress-refused-${id}`}
        title={flow.refused}
      >
        <TriangleAlertIcon className="mt-0.5 size-3.5 shrink-0" aria-hidden />
        <span className="text-xs">{t('admin.firewall.egress.refused', { reason: flow.refused })}</span>
      </span>
    );
  const destinations = flow.destinations ?? [];
  if (destinations.length === 0)
    return <span className="text-muted-foreground">{t('admin.firewall.egress.noDestination')}</span>;
  return (
    <ul className="space-y-0.5" data-testid={`egress-destinations-${id}`}>
      {destinations.map((destination: EgressDestination) => (
        <li key={destinationText(destination)} className="flex items-center gap-1.5">
          <span className="font-mono text-xs text-foreground">{destinationText(destination)}</span>
          <span className="text-2xs text-muted-foreground">
            {t(`admin.firewall.egress.kinds.${kindKey(destination.kind)}`)}
          </span>
        </li>
      ))}
    </ul>
  );
}

const KINDS = ['host', 'cluster', 'fqdn', 'pinned'] as const;
const kindKey = (kind: string | undefined) => KINDS.find((known) => known === kind) ?? 'host';

function JobUses({ tenantId, flow }: { tenantId: string; flow: ConnectionEgressFlow }) {
  const { t } = useTranslation();
  const jobs = flow.jobs ?? [];
  if (jobs.length === 0)
    return <span className="text-muted-foreground">{t('admin.firewall.egress.noJob')}</span>;
  const projectId = flow.project_id ?? '';
  return (
    <ul className="space-y-0.5" data-testid={`egress-jobs-${flow.connection_id ?? ''}`}>
      {jobs.map((use: EgressJobUse) => (
        <li key={use.job_id} className="flex flex-wrap items-center gap-1.5">
          <EntityRefView
            kind="job"
            reference={{
              status: 'found',
              id: use.job_id ?? '',
              name: use.job_name,
              href: use.job_id
                ? `/${tenantId}/projects/${enc(projectId)}/jobs/${enc(use.job_id)}`
                : undefined,
            }}
          />
          {use.cited && <Badge variant="secondary">{t('admin.firewall.egress.cited')}</Badge>}
          {(use.bindings ?? []).map((role) => (
            <Badge key={role} variant="outline">
              {t(`admin.firewall.egress.roles.${role === 'destination' ? 'destination' : 'source'}`)}
            </Badge>
          ))}
        </li>
      ))}
    </ul>
  );
}

export function EgressFlows({ tenantId }: { tenantId: string }) {
  const { t } = useTranslation();
  const flows = useQuery(egressFlowsQuery(tenantId));
  const columns: ListColumn<ConnectionEgressFlow>[] = [
    {
      id: 'connection',
      header: t('admin.firewall.egress.columns.connection'),
      sortValue: (flow) => flow.connection_name ?? '',
      cell: (flow) => (
        <span className="flex flex-col gap-0.5">
          <EntityRefView
            kind="connection"
            reference={{
              status: 'found',
              id: flow.connection_id ?? '',
              name: flow.connection_name,
              href:
                flow.connection_id && flow.project_id
                  ? connectionHref.connection(tenantId, flow.project_id, flow.connection_id)
                  : undefined,
            }}
          />
          <span className="inline-flex items-center gap-1.5 text-2xs text-muted-foreground">
            <span className="font-mono">{flow.connection_type ?? '—'}</span>
            {flow.managed && <Badge variant="secondary">{t('admin.firewall.egress.managed')}</Badge>}
          </span>
        </span>
      ),
    },
    {
      id: 'project',
      header: t('admin.firewall.egress.columns.project'),
      cell: (flow) => <EntityRef tenantId={tenantId} kind="project" id={flow.project_id} />,
    },
    {
      id: 'destinations',
      header: t('admin.firewall.egress.columns.destinations'),
      cell: (flow) => <Destinations flow={flow} />,
    },
    {
      id: 'jobs',
      header: t('admin.firewall.egress.columns.jobs'),
      cell: (flow) => <JobUses tenantId={tenantId} flow={flow} />,
    },
  ];
  return (
    <section data-testid="egress-flows">
      <ResourceListPage<ConnectionEgressFlow>
        title={t('admin.firewall.egress.title')}
        description={t('admin.firewall.egress.description')}
        state={{ isPending: flows.isPending, error: flows.error, data: asPage(flows.data) }}
        columns={columns}
        rowKey={(flow) => flow.connection_id ?? ''}
        search={{ placeholder: t('admin.firewall.egress.searchPlaceholder'), text: egressSearchText }}
        pagination={{ mode: 'client', size: 20 }}
        empty={{
          title: t('admin.firewall.egress.empty.title'),
          description: t('admin.firewall.egress.empty.description'),
        }}
        testId="egress-flows-list"
      />
    </section>
  );
}
