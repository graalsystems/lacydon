// SPDX-License-Identifier: Apache-2.0
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import { Link } from '@tanstack/react-router';
import { BellOffIcon } from 'lucide-react';
import { useTranslation } from 'react-i18next';
import { toast } from 'sonner';
import { currentUserQuery, jobQuery, projectsQuery, workflowQuery } from '@/api/queries';
import { ResourceDetailPage, ResourceListPage, type DetailTab, type ListColumn } from '@/components/patterns';
import { Badge } from '@/components/ui/badge';
import { Button } from '@/components/ui/button';
import { Spinner } from '@/components/ui/spinner';
import { memberName, membersQuery } from '@/features/access/access-api';
import { KerberosMemberCard } from '@/features/admin/kerberos/kerberos-member-card';
import { ActivityFeed } from './activity-feed';
import { isProfileTab, type ProfileTab } from './profile-tabs';
import { socialFailureMessage } from './social-messages';
import { asSocialType, followingQuery, socialKeys, unfollow, type SocialResourceType } from './social-api';

/**
 * The current user's profile (social panel, #52) — `/$tenant/me`, "Profile" and
 * "Following" entries of the user menu:
 *   - **My feed**: `GET /activities?resource_type=user&resource_id=<me>` — my actions AND the activity
 *     of what I follow (`SocialManager`: a user's timeline is computed);
 *   - **Following**: `GET /users/{me}/following`, with "Unfollow" per row.
 *
 * The user comes from `GET /me`: we never read someone else's profile here (the contract would
 * allow it under `/user/read`, that is not the purpose of the screen).
 */

export function ProfilePage({
  tenantId,
  tab,
  onTabChange,
}: {
  tenantId: string;
  tab: ProfileTab;
  onTabChange: (tab: ProfileTab) => void;
}) {
  const { t } = useTranslation();
  const me = useQuery(currentUserQuery(tenantId));
  const userId = me.data?.id ?? '';
  const name =
    [me.data?.firstname, me.data?.lastname].filter(Boolean).join(' ') || me.data?.username || userId;
  const tabs: DetailTab[] = [
    {
      id: 'feed',
      label: t('social.profile.tabs.feed'),
      content: () => <ActivityFeed tenantId={tenantId} type="user" id={userId} testId="profile-feed" />,
    },
    {
      id: 'following',
      label: t('social.profile.tabs.following'),
      content: () => <Following tenantId={tenantId} userId={userId} />,
    },
    {
      // ADR 0114 (KG2e): what a workstation must know to obtain a ticket from the managed KDC through SSO.
      id: 'kerberos',
      label: t('social.profile.tabs.kerberos'),
      content: () => <KerberosMemberCard tenantId={tenantId} />,
    },
  ];
  return (
    <ResourceDetailPage
      title={name}
      description={t('social.profile.subtitle')}
      meta={
        me.data?.email ? (
          <span className="font-mono text-2xs text-muted-foreground">{me.data.email}</span>
        ) : undefined
      }
      state={{ isPending: me.isPending, error: me.error, found: !me.isSuccess || Boolean(userId) }}
      tabs={tabs}
      activeTab={tab}
      onTabChange={(next) => onTabChange(isProfileTab(next) ? next : 'feed')}
      testId="profile"
    />
  );
}

type FollowedRef = { id: string; type?: string };

/**
 * The name of a followed resource, and its screen when we know how to reach it. Never made up: failing that,
 * the id.
 */
function FollowedName({ tenantId, item }: { tenantId: string; item: FollowedRef }) {
  const type = asSocialType(item.type);
  const projects = useQuery({ ...projectsQuery(tenantId), enabled: type === 'project' });
  const job = useQuery({ ...jobQuery(tenantId, item.id), enabled: type === 'job' });
  const workflow = useQuery({ ...workflowQuery(tenantId, item.id), enabled: type === 'workflow' });
  const members = useQuery({ ...membersQuery(tenantId), enabled: type === 'user' });
  let name: string | undefined;
  let href: string | undefined;
  if (type === 'project') {
    name = projects.data?.items.find((project) => project.id === item.id)?.name;
    href = `/${tenantId}/projects/${item.id}`;
  } else if (type === 'job') {
    name = job.data?.name;
    href = job.data?.project_id ? `/${tenantId}/projects/${job.data.project_id}/jobs/${item.id}` : undefined;
  } else if (type === 'workflow') {
    name = workflow.data?.name;
    href = workflow.data?.project_id
      ? `/${tenantId}/projects/${workflow.data.project_id}/workflows/${item.id}`
      : undefined;
  } else if (type === 'user') {
    const member = members.data?.find((candidate) => candidate.id === item.id);
    name = member ? memberName(member) : undefined;
    href = `/${tenantId}/members/${item.id}`;
  }
  const label = name ?? item.id;
  const target: string | undefined = href;
  return target ? (
    <Link to={target} className="font-mono text-xs text-signal-text underline underline-offset-2">
      {label}
    </Link>
  ) : (
    <span className="font-mono text-xs text-foreground">{label}</span>
  );
}

function Unfollow({ tenantId, userId, item }: { tenantId: string; userId: string; item: FollowedRef }) {
  const { t } = useTranslation();
  const queryClient = useQueryClient();
  const type = asSocialType(item.type);
  const remove = useMutation({
    mutationFn: () => unfollow(type as SocialResourceType, item.id),
    onSuccess: async () => {
      toast.success(t('social.profile.unfollowed'));
      await Promise.all([
        queryClient.invalidateQueries({ queryKey: socialKeys.following(tenantId, userId) }),
        queryClient.invalidateQueries({ queryKey: [tenantId, 'social', 'followers'] }),
        queryClient.invalidateQueries({ queryKey: [tenantId, 'social', 'timeline'] }),
      ]);
    },
    onError: (error) => toast.error(socialFailureMessage(t, error, 'follow')),
  });
  // A type unknown to the console has no known unfollow route: no action.
  if (!type) return null;
  return (
    <Button
      variant="ghost"
      size="sm"
      disabled={remove.isPending}
      onClick={() => remove.mutate()}
      data-testid={`following-unfollow-${item.id}`}
    >
      {remove.isPending ? <Spinner /> : <BellOffIcon />}
      {t('social.profile.unfollow')}
    </Button>
  );
}

function Following({ tenantId, userId }: { tenantId: string; userId: string }) {
  const { t } = useTranslation();
  const following = useQuery({ ...followingQuery(tenantId, userId), enabled: Boolean(userId) });
  const items = following.data ?? [];
  const columns: ListColumn<FollowedRef>[] = [
    {
      id: 'type',
      header: t('social.profile.columns.type'),
      sortValue: (row) => row.type ?? '',
      cell: (row) => {
        const type = asSocialType(row.type);
        return <Badge variant="secondary">{type ? t(`social.typeNames.${type}`) : (row.type ?? '—')}</Badge>;
      },
    },
    {
      id: 'name',
      header: t('social.profile.columns.name'),
      cell: (row) => <FollowedName tenantId={tenantId} item={row} />,
    },
  ];
  return (
    <ResourceListPage<FollowedRef>
      title={t('social.profile.tabs.following')}
      description={t('social.profile.followingHelp')}
      state={{
        isPending: following.isPending,
        error: following.error,
        data: following.data
          ? { items, total: items.length, page: 0, size: items.length, pages: 1 }
          : undefined,
      }}
      columns={columns}
      rowKey={(row) => `${row.type ?? ''}:${row.id}`}
      rowActions={(row) => <Unfollow tenantId={tenantId} userId={userId} item={row} />}
      defaultSort={{ columnId: 'type', direction: 'asc' }}
      pagination={{ mode: 'client', size: 20 }}
      empty={{ title: t('social.profile.empty.title'), description: t('social.profile.empty.description') }}
      testId="following-list"
    />
  );
}
