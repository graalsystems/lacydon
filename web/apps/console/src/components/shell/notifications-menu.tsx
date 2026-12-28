// SPDX-License-Identifier: Apache-2.0
import { Link } from '@tanstack/react-router';
import {
  BellIcon,
  CircleCheckIcon,
  CircleXIcon,
  InfoIcon,
  SparklesIcon,
  TriangleAlertIcon,
  type LucideIcon,
} from 'lucide-react';
import { useState } from 'react';
import { useTranslation } from 'react-i18next';
import { Button } from '@/components/ui/button';
import { Popover, PopoverContent, PopoverTrigger } from '@/components/ui/popover';
import { NOTIFICATIONS_WINDOW } from '@/api/queries';
import { formatRelative } from '@/lib/format';
import { cn } from '@/lib/utils';
import type { AppNotification, NotificationKind } from './types';

const ICONS: Record<NotificationKind, { icon: LucideIcon; className: string }> = {
  success: { icon: CircleCheckIcon, className: 'text-success' },
  failure: { icon: CircleXIcon, className: 'text-danger' },
  agent: { icon: SparklesIcon, className: 'text-agent' },
  warning: { icon: TriangleAlertIcon, className: 'text-warning' },
  info: { icon: InfoIcon, className: 'text-muted-foreground' },
};

export function NotificationsMenu({
  tenantId,
  notifications,
  now,
  onMarkAllRead,
}: {
  tenantId: string;
  notifications: AppNotification[];
  now: Date;
  onMarkAllRead?: () => void;
}) {
  const { t, i18n } = useTranslation();
  const unread = notifications.filter((n) => n.unread).length;
  // All that was asked for came, and all of it is unread: there may be older ones.
  const more = unread === notifications.length && unread >= NOTIFICATIONS_WINDOW;
  const unreadText = t(more ? 'topbar.unreadOrMore' : 'topbar.unread', { count: unread });
  const [open, setOpen] = useState(false);
  const close = () => setOpen(false);
  const pageHref: string = `/${tenantId}/notifications`;
  return (
    <Popover open={open} onOpenChange={setOpen}>
      <PopoverTrigger asChild>
        <Button
          variant="ghost"
          size="icon-sm"
          className="relative"
          // The dot says it to who sees it, the name to who does not. No live region: it would be read
          // at each notification.
          aria-label={unread > 0 ? `${t('topbar.notifications')}, ${unreadText}` : t('topbar.notifications')}
        >
          <BellIcon />
          {unread > 0 && (
            <span
              // Purple when the most recent unread one comes from an agent: that is the shot of act 7.
              className={cn(
                'absolute top-1 right-1 size-2 rounded-full border-2 border-surface-1',
                notifications.find((n) => n.unread)?.kind === 'agent' ? 'bg-agent' : 'bg-signal',
              )}
              data-testid="notifications-unread"
              aria-hidden
            />
          )}
        </Button>
      </PopoverTrigger>
      <PopoverContent align="end" className="w-96 gap-0 p-0">
        <div className="flex items-center justify-between border-b px-3 py-2.5">
          <div>
            <p className="text-sm font-medium">{t('topbar.notifications')}</p>
            <p className="text-xs text-muted-foreground">{unreadText}</p>
          </div>
          <Button variant="ghost" size="xs" onClick={onMarkAllRead} disabled={!onMarkAllRead || unread === 0}>
            {t('topbar.markAllRead')}
          </Button>
        </div>
        <ul className="max-h-96 divide-y overflow-y-auto">
          {notifications.map((notification) => {
            const { icon: Icon, className } = ICONS[notification.kind];
            const content = (
              <>
                <Icon className={cn('mt-0.5 size-4 shrink-0', className)} aria-hidden />
                <div className="min-w-0 flex-1">
                  <p className="truncate text-sm text-foreground">{notification.title}</p>
                  <p className="truncate text-xs text-muted-foreground">{notification.detail}</p>
                  {notification.sender && (
                    <p className="truncate text-2xs text-muted-foreground">
                      {t(notification.sender.application ? 'topbar.sentByApplication' : 'topbar.sentBy', {
                        name: notification.sender.name,
                      })}
                    </p>
                  )}
                </div>
                <div className="flex shrink-0 flex-col items-end gap-1">
                  <span className="text-2xs text-muted-foreground">
                    {formatRelative(new Date(notification.at), now, i18n.language)}
                  </span>
                  {notification.unread && <span className="size-1.5 rounded-full bg-signal" aria-hidden />}
                </div>
              </>
            );
            const row = 'flex gap-3 px-3 py-2.5';
            const owner = notification.tenantId ?? tenantId;
            const href: string | undefined = notification.link && `/${owner}${notification.link}`;
            return (
              <li
                key={notification.id}
                className="hover:bg-surface-3/60"
                data-notification-kind={notification.kind}
                data-unread={notification.unread ? 'true' : 'false'}
              >
                {href ? (
                  <Link
                    to={href}
                    // Preloading another organization's page would sign the console into it.
                    preload={owner === tenantId ? undefined : false}
                    className={cn(
                      row,
                      'outline-none focus-visible:ring-3 focus-visible:ring-ring/50 focus-visible:ring-inset',
                    )}
                    onClick={close}
                  >
                    {content}
                  </Link>
                ) : (
                  <div className={row}>{content}</div>
                )}
              </li>
            );
          })}
        </ul>
        <div className="border-t p-1.5">
          <Button asChild variant="ghost" size="sm" className="w-full">
            <Link to={pageHref} onClick={close}>
              {t('topbar.viewAll')}
            </Link>
          </Button>
        </div>
      </PopoverContent>
    </Popover>
  );
}
