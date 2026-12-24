// SPDX-License-Identifier: Apache-2.0
import { useQuery } from '@tanstack/react-query';
import { LockKeyholeIcon, PlusIcon } from 'lucide-react';
import { useTranslation } from 'react-i18next';
import { projectsQuery } from '@/api/queries';
import { asPage, ResourceListPage, type ListColumn, type ListFilter } from '@/components/patterns';
import { LabelChips } from '@/features/data/definition';
import { EntityRef } from '@/features/references/entity-ref';
import { shortId } from '@/features/references/reference-kinds';
import { formatRelative } from '@/lib/format';
import { accessHref, secretsQuery, type ContractSecret } from '../access-api';
import { otherLabels, projectsOf, secretDestinations, secretProject, useSecretUsage } from './secret-usage';
import { SecretDestinations, SecretUsageList } from './secret-usage-view';

/** Value of the "no project" filter (never a project id: those start with a letter). */
const NO_PROJECT = '__none__';
/** Names shown in the "Used by" cell; the rest as "+N". */
const USAGE_SHOWN = 2;

/**
 * Secrets — list (porting README #45; DM-13 review). `GET /secrets` is at tenant level:
 * the `Secret` schema has no `project_id`. No value here — the backend returns the sealed value in
 * lists, `redact` removes it before the cache.
 *
 * Attachment (Vincent's feedback of 2026-11-06): the PROJECT of the `graal.systems/project` label (name +
 * link, filter by project), the DESTINATION of the `lowcode-host` / `lowcode-api-host` labels, and "Utilisé
 * par" — the jobs and connections that name the secret (`secret-usage.ts`: one read of the tenant's
 * jobs, one of the connections per named project, never one per row).
 */
export function SecretsPage({ tenantId }: { tenantId: string }) {
  const { t, i18n } = useTranslation();
  const secrets = useQuery(secretsQuery(tenantId));
  const projects = useQuery(projectsQuery(tenantId));
  const items = secrets.data ?? [];
  const usage = useSecretUsage(tenantId, items);
  const now = new Date();

  const projectName = (id: string) =>
    projects.data?.items.find((project) => project.id === id)?.name ?? shortId(id);

  const columns: ListColumn<ContractSecret>[] = [
    {
      id: 'name',
      header: t('access.secrets.columns.name'),
      sortValue: (secret) => secret.name ?? '',
      cell: (secret) => (
        <span className="inline-flex items-center gap-2">
          <LockKeyholeIcon className="size-3.5 shrink-0 text-muted-foreground" aria-hidden />
          <span className="font-mono text-xs text-foreground">{secret.name ?? secret.id}</span>
        </span>
      ),
    },
    {
      id: 'project',
      header: t('secretUsage.columns.project'),
      sortValue: (secret) => {
        const project = secretProject(secret);
        return project ? projectName(project) : '';
      },
      cell: (secret) => (
        <span data-testid="secret-project">
          <EntityRef tenantId={tenantId} kind="project" id={secretProject(secret)} />
        </span>
      ),
    },
    {
      id: 'destination',
      header: t('secretUsage.columns.destination'),
      sortValue: (secret) => secretDestinations(secret)[0] ?? '',
      cell: (secret) => <SecretDestinations hosts={secretDestinations(secret)} />,
    },
    {
      id: 'usedBy',
      header: t('secretUsage.columns.usedBy'),
      sortValue: (secret) => {
        const used = usage.of(secret.id);
        return used.jobs.length + used.connections.length;
      },
      cell: (secret) => (
        <SecretUsageList
          tenantId={tenantId}
          usage={usage.of(secret.id)}
          state={usage}
          limit={USAGE_SHOWN}
          testId="secret-used-by"
        />
      ),
    },
    {
      id: 'description',
      header: t('access.secrets.columns.description'),
      cell: (secret) => (
        <span className="block max-w-72 truncate text-muted-foreground">{secret.description ?? '—'}</span>
      ),
    },
    {
      id: 'labels',
      header: t('access.secrets.columns.labels'),
      cell: (secret) => <LabelChips labels={otherLabels(secret.labels)} />,
    },
    {
      id: 'updated',
      header: t('access.secrets.columns.updated'),
      align: 'end',
      className: 'whitespace-nowrap',
      headClassName: 'whitespace-nowrap',
      sortValue: (secret) => secret.updated ?? '',
      cell: (secret) => (
        <span className="text-muted-foreground">
          {secret.updated ? formatRelative(new Date(secret.updated), now, i18n.language) : '—'}
        </span>
      ),
    },
  ];

  // IN-MEMORY filter (`GET /secrets` has no parameter): the projects named by the labels, plus
  // "no project". A label project absent from the list (deleted, no permission) keeps its short id.
  const filters: ListFilter<ContractSecret>[] = [
    {
      id: 'project',
      label: t('secretUsage.columns.project'),
      options: [
        ...projectsOf(items)
          .map((id) => ({ value: id, label: projectName(id) }))
          .sort((a, b) => a.label.localeCompare(b.label)),
        { value: NO_PROJECT, label: t('secretUsage.noProject') },
      ],
      match: (secret, value) => (secretProject(secret) ?? NO_PROJECT) === value,
    },
  ];

  return (
    <ResourceListPage<ContractSecret>
      title={t('access.secrets.title')}
      description={t('access.secrets.subtitle', { tenant: tenantId })}
      state={{ isPending: secrets.isPending, error: secrets.error, data: asPage(secrets.data) }}
      columns={columns}
      rowKey={(secret) => secret.id ?? secret.name ?? ''}
      rowHref={(secret) => (secret.id ? accessHref.secret(tenantId, secret.id) : undefined)}
      search={{
        placeholder: t('access.secrets.searchPlaceholder'),
        text: (secret) => {
          const project = secretProject(secret);
          return [
            secret.name,
            secret.description,
            project ? projectName(project) : '',
            ...secretDestinations(secret),
          ].join(' ');
        },
      }}
      filters={filters}
      defaultSort={{ columnId: 'name', direction: 'asc' }}
      pagination={{ mode: 'client', size: 20 }}
      primaryAction={{
        label: t('access.secrets.new'),
        icon: PlusIcon,
        to: `${accessHref.secrets(tenantId)}/new`,
        permission: '/secret/create',
        resource: { type: 'tenant', id: tenantId },
      }}
      empty={{ title: t('access.secrets.empty.title'), description: t('access.secrets.empty.description') }}
      testId="secrets-list"
    />
  );
}
