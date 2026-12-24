// SPDX-License-Identifier: Apache-2.0
import { useQuery } from '@tanstack/react-query';
import { KeyRoundIcon, PlusIcon } from 'lucide-react';
import { useTranslation } from 'react-i18next';
import { assignmentsQuery, identitiesQuery } from '@/api/queries';
import { activeRows } from '@/features/security/expiry';
import { AgentBadge, asPage, ResourceListPage, type ListColumn } from '@/components/patterns';
import { Badge } from '@/components/ui/badge';
import { formatRelative } from '@/lib/format';
import { accessHref, applicationsQuery, type TokenKind } from '../access-api';

/**
 * Tokens and agents — list (porting README #16-19; C15 "tokens screen" review, CW-05). Two kinds
 * of machine identities, both `client_credentials` Keycloak clients whose `id` is the
 * `client_id`:
 *   - **agent token** (`/identities`): NO permission until a role is granted to it
 *     (measured in workstream 11) — the identity to give an AI agent (act 7b);
 *   - **personal API token** (`/applications`): it carries the `user` claim of its creator
 *     and acts with THEIR permissions (FI-04 review, `RbacIT:181`). The screen says so, without embellishing.
 *
 * No secret here: `redact` removes them before the cache (`access-api.ts`).
 */
type TokenRow = {
  kind: TokenKind;
  id: string;
  name: string;
  description?: string | undefined;
  created?: string | undefined;
};

export function TokensPage({ tenantId }: { tenantId: string }) {
  const { t, i18n } = useTranslation();
  const identities = useQuery(identitiesQuery(tenantId));
  const applications = useQuery(applicationsQuery(tenantId));
  const assignments = useQuery(assignmentsQuery(tenantId));
  const now = new Date();

  const rows: TokenRow[] = [
    ...(identities.data ?? []).flatMap((identity): TokenRow[] =>
      identity.id
        ? [
            {
              kind: 'agent',
              id: identity.id,
              name: identity.name ?? identity.id,
              description: identity.description,
              created: identity.created,
            },
          ]
        : [],
    ),
    ...(applications.data ?? []).flatMap((application): TokenRow[] =>
      application.id
        ? [
            {
              kind: 'api',
              id: application.id,
              name: application.name ?? application.id,
              description: application.description,
              created: application.created,
            },
          ]
        : [],
    ),
  ];
  const rights = new Map<string, number>();
  for (const row of activeRows(assignments.data)) {
    const principal = row.assignment?.principal_id;
    if (principal) rights.set(principal, (rights.get(principal) ?? 0) + 1);
  }

  const columns: ListColumn<TokenRow>[] = [
    {
      id: 'name',
      header: t('access.tokens.columns.name'),
      sortValue: (row) => row.name,
      cell: (row) => (
        <span className="inline-flex min-w-0 items-center gap-2">
          <KeyRoundIcon className="size-3.5 shrink-0 text-muted-foreground" aria-hidden />
          <span className="truncate font-medium text-foreground">{row.name}</span>
          {row.kind === 'agent' && <AgentBadge client="mcp" />}
        </span>
      ),
    },
    {
      id: 'kind',
      header: t('access.tokens.columns.kind'),
      sortValue: (row) => row.kind,
      cell: (row) => (
        <Badge variant={row.kind === 'agent' ? 'info' : 'secondary'}>
          {t(`access.tokens.kinds.${row.kind}`)}
        </Badge>
      ),
    },
    {
      id: 'clientId',
      header: t('access.tokens.columns.clientId'),
      cell: (row) => <span className="font-mono text-xs text-muted-foreground">{row.id}</span>,
    },
    {
      id: 'rights',
      header: t('access.tokens.columns.rights'),
      align: 'end',
      sortValue: (row) => rights.get(row.id) ?? 0,
      cell: (row) =>
        row.kind === 'api' ? (
          <span className="text-2xs text-muted-foreground">{t('access.tokens.inheritsShort')}</span>
        ) : (
          <span className="font-mono text-xs text-muted-foreground tabular-nums">
            {assignments.data ? (rights.get(row.id) ?? 0) : '—'}
          </span>
        ),
    },
    {
      id: 'created',
      header: t('access.tokens.columns.created'),
      align: 'end',
      className: 'whitespace-nowrap',
      headClassName: 'whitespace-nowrap',
      sortValue: (row) => row.created ?? '',
      cell: (row) => (
        <span className="text-muted-foreground">
          {row.created ? formatRelative(new Date(row.created), now, i18n.language) : '—'}
        </span>
      ),
    },
  ];

  return (
    <ResourceListPage<TokenRow>
      title={t('access.tokens.title')}
      description={t('access.tokens.subtitle', { tenant: tenantId })}
      state={{
        isPending: identities.isPending || applications.isPending,
        error: identities.error ?? applications.error,
        data: asPage(identities.isPending || applications.isPending ? undefined : rows),
      }}
      columns={columns}
      rowKey={(row) => `${row.kind}:${row.id}`}
      rowHref={(row) => accessHref.token(tenantId, row.kind, row.id)}
      search={{
        placeholder: t('access.tokens.searchPlaceholder'),
        text: (row) => `${row.name} ${row.description ?? ''} ${row.id}`,
      }}
      filters={[
        {
          id: 'kind',
          label: t('access.tokens.columns.kind'),
          options: (['agent', 'api'] as const).map((kind) => ({
            value: kind,
            label: t(`access.tokens.kinds.${kind}`),
          })),
          match: (row, value) => row.kind === value,
        },
      ]}
      defaultSort={{ columnId: 'created', direction: 'desc' }}
      pagination={{ mode: 'client', size: 20 }}
      // No guard: any user can create a personal API token. The wizard reserves the
      // "agent" kind only to `/identity/create` (`token-wizard.tsx`).
      primaryAction={{ label: t('access.tokens.new'), icon: PlusIcon, to: accessHref.newToken(tenantId) }}
      empty={{ title: t('access.tokens.empty.title'), description: t('access.tokens.empty.description') }}
      testId="tokens-list"
    />
  );
}
