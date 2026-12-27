// SPDX-License-Identifier: Apache-2.0
import { useQuery } from '@tanstack/react-query';
import { Link } from '@tanstack/react-router';
import {
  CheckCheckIcon,
  CircleCheckIcon,
  CircleXIcon,
  InfoIcon,
  SparklesIcon,
  TriangleAlertIcon,
  type LucideIcon,
} from 'lucide-react';
import { useMemo } from 'react';
import { useTranslation } from 'react-i18next';
import { notificationsQuery } from '@/api/queries';
import type { ContractNotification } from '@/api/contract';
import { AgentBadge, asPage, ResourceListPage, type ListColumn } from '@/components/patterns';
import type { NotificationKind } from '@/components/shell/types';
import { Button } from '@/components/ui/button';
import { toAppNotifications } from '@/features/shell/live-agents';
import { useSeenNotifications } from '@/features/shell/use-seen-notifications';
import { formatRelative } from '@/lib/format';
import { cn } from '@/lib/utils';

const ICONS: Record<NotificationKind, { icon: LucideIcon; className: string }> = {
  success: { icon: CircleCheckIcon, className: 'text-success' },
  failure: { icon: CircleXIcon, className: 'text-danger' },
  agent: { icon: SparklesIcon, className: 'text-agent' },
  warning: { icon: TriangleAlertIcon, className: 'text-warning' },
  info: { icon: InfoIcon, className: 'text-muted-foreground' },
};
const KINDS: NotificationKind[] = ['agent', 'success', 'failure', 'warning', 'info'];

type Row = ReturnType<typeof toAppNotifications>[number] & {
  actor: string | undefined;
  tool: string | undefined;
};

/**
 * Activity — the full notifications page (porting README #89; "Activity" entry of the
 * navigation). Same source as the bell and the Agents panel: `GET /notifications`, polled
 * every 4 s. An agent notification (`icon: 'agent'`, `vars.actor`, `vars.tool`) carries the
 * Agent badge: it is the visible trace of act 7.
 *
 * The backend keeps the last 100 notifications of a recipient: this page asks for all of them.
 */
export function NotificationsPage({ tenantId }: { tenantId: string }) {
  const { t, i18n } = useTranslation();
  const feed = useQuery(notificationsQuery(tenantId, true, 100));
  const { readUpTo, markAllRead } = useSeenNotifications(feed.data ?? []);
  const now = new Date();

  const rows: Row[] | undefined = useMemo(() => {
    if (!feed.data) return undefined;
    const raw: readonly ContractNotification[] = feed.data;
    const byKey = [...raw].reverse();
    return toAppNotifications(raw, new Date(), readUpTo).map((notification, index) => {
      const vars = byKey[index]?.vars ?? {};
      return {
        ...notification,
        actor: typeof vars['actor'] === 'string' ? vars['actor'] : undefined,
        tool: typeof vars['tool'] === 'string' ? vars['tool'] : undefined,
      };
    });
  }, [feed.data, readUpTo]);
  const unread = rows?.filter((row) => row.unread).length ?? 0;

  const columns: ListColumn<Row>[] = [
    {
      id: 'kind',
      header: t('admin.notifications.columns.kind'),
      sortValue: (row) => row.kind,
      cell: (row) => {
        const { icon: Icon, className } = ICONS[row.kind];
        return (
          <span className="inline-flex items-center gap-2 whitespace-nowrap">
            <Icon className={cn('size-4 shrink-0', className)} aria-hidden />
            <span className="text-muted-foreground">{t(`admin.notifications.kinds.${row.kind}`)}</span>
          </span>
        );
      },
    },
    {
      id: 'title',
      header: t('admin.notifications.columns.title'),
      cell: (row) => (
        <span className="flex min-w-0 items-start gap-2">
          <span
            className={cn(
              'mt-1.5 size-1.5 shrink-0 rounded-full',
              row.unread ? 'bg-signal' : 'bg-transparent',
            )}
            aria-hidden
          />
          <span className="min-w-0">
            <span className="block truncate text-foreground">
              {row.link ? (
                <Link
                  to={`/${row.tenantId ?? tenantId}${row.link}` as string}
                  // Preloading another organization's page would sign the console into it.
                  preload={row.tenantId && row.tenantId !== tenantId ? false : undefined}
                  className="rounded-sm underline underline-offset-4 outline-none focus-visible:ring-3 focus-visible:ring-ring/50"
                >
                  {row.title}
                </Link>
              ) : (
                row.title
              )}
              {row.unread && <span className="sr-only"> — {t('admin.notifications.unread')}</span>}
            </span>
            <span className="block max-w-xl truncate text-2xs text-muted-foreground">{row.detail}</span>
            {row.sender && (
              <span className="block max-w-xl truncate text-2xs text-muted-foreground">
                {t(row.sender.application ? 'topbar.sentByApplication' : 'topbar.sentBy', {
                  name: row.sender.name,
                })}
              </span>
            )}
          </span>
        </span>
      ),
    },
    {
      id: 'actor',
      header: t('admin.notifications.columns.actor'),
      cell: (row) =>
        row.actor ? (
          <span className="inline-flex items-center gap-2">
            <AgentBadge />
            <span className="font-mono text-2xs text-muted-foreground">
              {row.actor}
              {row.tool ? ` · ${row.tool}` : ''}
            </span>
          </span>
        ) : (
          <span className="text-muted-foreground">—</span>
        ),
    },
    {
      id: 'at',
      header: t('admin.notifications.columns.at'),
      align: 'end',
      className: 'whitespace-nowrap',
      headClassName: 'whitespace-nowrap',
      sortValue: (row) => row.at,
      cell: (row) => (
        <span className="text-muted-foreground">{formatRelative(new Date(row.at), now, i18n.language)}</span>
      ),
    },
  ];

  return (
    <ResourceListPage<Row>
      title={t('admin.notifications.title')}
      description={t('admin.notifications.subtitle')}
      meta={<span className="text-2xs text-subtle-foreground">{t('admin.notifications.retention')}</span>}
      state={{ isPending: feed.isPending, error: feed.error, data: asPage(rows) }}
      columns={columns}
      rowKey={(row) => row.id}
      search={{
        placeholder: t('admin.notifications.searchPlaceholder'),
        text: (row) =>
          `${row.title} ${row.detail} ${row.actor ?? ''} ${row.tool ?? ''} ${row.sender?.name ?? ''}`,
      }}
      filters={[
        {
          id: 'kind',
          label: t('admin.notifications.columns.kind'),
          options: KINDS.map((kind) => ({ value: kind, label: t(`admin.notifications.kinds.${kind}`) })),
          match: (row, value) => row.kind === value,
        },
      ]}
      defaultSort={{ columnId: 'at', direction: 'desc' }}
      pagination={{ mode: 'client', size: 20 }}
      secondaryActions={
        <Button
          size="sm"
          variant="outline"
          onClick={markAllRead}
          disabled={unread === 0}
          data-testid="notifications-mark-read"
        >
          <CheckCheckIcon />
          {t('admin.notifications.markAllRead', { count: unread })}
        </Button>
      }
      empty={{
        title: t('admin.notifications.empty.title'),
        description: t('admin.notifications.empty.description'),
      }}
      testId="notifications-list"
    />
  );
}
