// SPDX-License-Identifier: Apache-2.0
import { useQuery } from '@tanstack/react-query';
import { useTranslation } from 'react-i18next';
import type { ContractJob } from '@/api/contract';
import { jobsQuery } from '@/api/queries';
import { asPage, ResourceListPage, type ListColumn } from '@/components/patterns';
import { jobsBindingConnection, type BindingRole } from '@/features/jobs/connection-bindings';
import { BindingRoleBadge } from '@/features/jobs/job-bindings';
import { shortId } from '@/features/references/reference-kinds';

type UseRow = { job: ContractJob; role: BindingRole; prefix: string };

/**
 * « Utilisée par » (ADR 0109) : les jobs du projet qui LIENT cette connexion, leur rôle et leur préfixe.
 * Calculé dans la console sur la liste des jobs du projet — UNE requête (`jobsQuery`, page 0 de 200, celle
 * de la page des jobs et des références) : aucun détail de job n'est lu, le nom vient de la même liste.
 * Au-delà de 200 jobs, seule la première page est examinée, et l'écran le dit.
 */
export function ConnectionUsedBy({
  tenantId,
  projectId,
  connectionId,
}: {
  tenantId: string;
  projectId: string;
  connectionId: string;
}) {
  const { t } = useTranslation();
  const jobs = useQuery(jobsQuery(tenantId, projectId));
  const rows: UseRow[] | undefined = jobs.data
    ? jobsBindingConnection(jobs.data.items, connectionId)
    : undefined;
  const partial = jobs.data !== undefined && jobs.data.total > jobs.data.items.length;
  const columns: ListColumn<UseRow>[] = [
    {
      id: 'job',
      header: t('connectionBindings.usedBy.columns.job'),
      sortValue: (row) => row.job.name ?? '',
      // Le NOM du job, lu sur la même liste (règle 21) ; le lien est celui de la ligne (`rowHref`).
      cell: (row) => (
        <span className="font-mono text-xs" title={row.job.id}>
          {row.job.name ?? shortId(row.job.id ?? '')}
        </span>
      ),
    },
    {
      id: 'role',
      header: t('connectionBindings.usedBy.columns.role'),
      sortValue: (row) => row.role,
      cell: (row) => <BindingRoleBadge role={row.role} />,
    },
    {
      id: 'prefix',
      header: t('connectionBindings.usedBy.columns.prefix'),
      sortValue: (row) => row.prefix,
      cell: (row) => <span className="font-mono text-xs text-foreground">{row.prefix}</span>,
    },
  ];
  return (
    <ResourceListPage<UseRow>
      title={t('connectionBindings.usedBy.title')}
      description={
        partial
          ? `${t('connectionBindings.usedBy.description')} ${t('connectionBindings.usedBy.partial', { count: jobs.data?.items.length ?? 0 })}`
          : t('connectionBindings.usedBy.description')
      }
      state={{ isPending: jobs.isPending, error: jobs.error, data: asPage(rows) }}
      columns={columns}
      rowKey={(row) => `${row.job.id ?? ''}:${row.prefix}`}
      rowHref={(row) =>
        row.job.id
          ? `/${tenantId}/projects/${encodeURIComponent(projectId)}/jobs/${encodeURIComponent(row.job.id)}`
          : undefined
      }
      defaultSort={{ columnId: 'job', direction: 'asc' }}
      pagination={{ mode: 'client', size: 10 }}
      empty={{ title: t('connectionBindings.usedBy.empty') }}
      testId="connection-used-by"
    />
  );
}
