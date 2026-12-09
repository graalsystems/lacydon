// SPDX-License-Identifier: Apache-2.0
import { useQuery } from '@tanstack/react-query';
import { Link } from '@tanstack/react-router';
import { FingerprintIcon, LockIcon, PlusIcon, UsersRoundIcon } from 'lucide-react';
import { useTranslation } from 'react-i18next';
import { asPage, ResourceListPage, type ListColumn } from '@/components/patterns';
import { Badge } from '@/components/ui/badge';
import { Button } from '@/components/ui/button';
import { formatRelative } from '@/lib/format';
import { accessHref, memberName, membersQuery, type ContractMember } from '../access-api';
import { isScimMember } from '../scim/scim-api';
import { ScimBadge } from '../scim/scim-badge';

/**
 * Membres de l'organisation — les utilisateurs du tenant (porting README #2 : `/$tenant/members`).
 * `GET /users` : tableau nu. Aucun mot de passe ici : le backend rend `***************`, et `redact`
 * retire même ce masque. Les groupes et les fournisseurs d'identité sont à un clic (actions
 * secondaires), comme les affectations depuis la liste des rôles.
 */
export function MembersPage({ tenantId }: { tenantId: string }) {
  const { t, i18n } = useTranslation();
  const members = useQuery(membersQuery(tenantId));
  const now = new Date();

  const columns: ListColumn<ContractMember>[] = [
    {
      id: 'name',
      header: t('access.members.columns.name'),
      sortValue: memberName,
      cell: (member) => (
        <span className="inline-flex min-w-0 items-center gap-2">
          <span className="truncate font-medium text-foreground">{memberName(member)}</span>
          {member.locked && (
            <Badge variant="secondary">
              <LockIcon aria-hidden />
              {t('access.members.locked')}
            </Badge>
          )}
        </span>
      ),
    },
    {
      id: 'username',
      header: t('access.members.columns.username'),
      sortValue: (member) => member.username ?? '',
      cell: (member) => (
        <span className="font-mono text-xs text-muted-foreground">{member.username ?? '—'}</span>
      ),
    },
    {
      id: 'email',
      header: t('access.members.columns.email'),
      sortValue: (member) => member.email ?? '',
      cell: (member) => <span className="text-muted-foreground">{member.email ?? '—'}</span>,
    },
    {
      id: 'origin',
      header: t('access.members.columns.origin'),
      sortValue: (member) => member.origin ?? '',
      // ADR 0121 : un compte posé par l'annuaire porte le badge « SCIM » (`origin = scim`).
      cell: (member) =>
        isScimMember(member) ? (
          <ScimBadge testId={`member-scim-${member.id ?? ''}`} />
        ) : (
          <span className="text-2xs text-muted-foreground">{member.origin ?? '—'}</span>
        ),
    },
    {
      id: 'created',
      header: t('access.members.columns.created'),
      align: 'end',
      className: 'whitespace-nowrap',
      headClassName: 'whitespace-nowrap',
      sortValue: (member) => member.created ?? '',
      cell: (member) => (
        <span className="text-muted-foreground">
          {member.created ? formatRelative(new Date(member.created), now, i18n.language) : '—'}
        </span>
      ),
    },
  ];

  return (
    <ResourceListPage<ContractMember>
      title={t('access.members.title')}
      description={t('access.members.subtitle', { tenant: tenantId })}
      state={{ isPending: members.isPending, error: members.error, data: asPage(members.data) }}
      columns={columns}
      rowKey={(member) => member.id ?? member.username ?? ''}
      rowHref={(member) => (member.id ? accessHref.member(tenantId, member.id) : undefined)}
      search={{
        placeholder: t('access.members.searchPlaceholder'),
        text: (member) => `${memberName(member)} ${member.username ?? ''} ${member.email ?? ''}`,
      }}
      defaultSort={{ columnId: 'name', direction: 'asc' }}
      pagination={{ mode: 'client', size: 20 }}
      primaryAction={{
        label: t('access.members.new'),
        icon: PlusIcon,
        to: `${accessHref.members(tenantId)}/new`,
        permission: '/user/create',
        resource: { type: 'tenant', id: tenantId },
      }}
      secondaryActions={
        <>
          <Button asChild variant="outline" size="sm">
            <Link to={accessHref.groups(tenantId)} data-testid="members-groups-link">
              <UsersRoundIcon />
              {t('access.groups.title')}
            </Link>
          </Button>
          <Button asChild variant="outline" size="sm">
            <Link to={accessHref.identityProviders(tenantId)} data-testid="members-idp-link">
              <FingerprintIcon />
              {t('access.identityProviders.title')}
            </Link>
          </Button>
        </>
      }
      empty={{ title: t('access.members.empty.title'), description: t('access.members.empty.description') }}
      testId="members-list"
    />
  );
}
