// SPDX-License-Identifier: Apache-2.0
import { SearchIcon, SparklesIcon } from 'lucide-react';
import { Fragment } from 'react';
import { useTranslation } from 'react-i18next';
import {
  Breadcrumb,
  BreadcrumbItem,
  BreadcrumbList,
  BreadcrumbPage,
  BreadcrumbSeparator,
} from '@/components/ui/breadcrumb';
import { Button } from '@/components/ui/button';
import { Kbd, KbdGroup } from '@/components/ui/kbd';
import { Separator } from '@/components/ui/separator';
import { SidebarTrigger } from '@/components/ui/sidebar';
import { Tooltip, TooltipContent, TooltipTrigger } from '@/components/ui/tooltip';
import { modKey } from '@/lib/use-hotkey';
import { cn } from '@/lib/utils';
import { NotificationsMenu } from './notifications-menu';
import { ProjectSwitcher } from './project-switcher';
import { TenantSwitcher } from './tenant-switcher';
import type { AppNotification, Crumb, CurrentUser, ProjectSwitch, Tenant } from './types';
import { UserMenu } from './user-menu';

export type TopBarProps = {
  crumbs: Crumb[];
  tenants: Tenant[];
  tenant: Tenant;
  /** Tenant projects; the breadcrumb selector only appears with an open project (`current`). */
  project?: ProjectSwitch;
  user: CurrentUser;
  notifications: AppNotification[];
  /** "Mark all as read": absent = inert button (design lab). */
  onMarkAllRead?: () => void;
  now: Date;
  agentsOnline: number;
  agentsOpen: boolean;
  onToggleAgents: () => void;
  onOpenPalette: () => void;
  /** Switching organization = switching URL (/$tenant/…) AND realm: the route decides. */
  onSelectTenant?: (tenant: Tenant) => void;
  onSignOut?: () => void;
  /** User profile ("My feed", "Following"): absent = inert entries (design lab). */
  onOpenProfile?: (tab: 'feed' | 'following') => void;
  /** Preferences (theme, language; local storage): absent = inert entry (design lab). */
  onOpenPreferences?: () => void;
  /** Interactive API documentation: absent = entry hidden (design lab). */
  onOpenApiDocs?: () => void;
};

/** Top bar: breadcrumb (tenant ▾ / …), ⌘K, Agents ⌘J, notifications, user menu. */
export function TopBar({
  crumbs,
  tenants,
  tenant,
  project,
  user,
  notifications,
  onMarkAllRead,
  now,
  agentsOnline,
  agentsOpen,
  onToggleAgents,
  onOpenPalette,
  onSelectTenant,
  onSignOut,
  onOpenProfile,
  onOpenPreferences,
  onOpenApiDocs,
}: TopBarProps) {
  const { t } = useTranslation();
  const mod = modKey();
  return (
    <header className="rule-aurora flex h-12 shrink-0 items-center gap-2 border-b bg-background px-2.5">
      <SidebarTrigger className="text-muted-foreground" />
      <Separator orientation="vertical" className="mx-0.5 data-[orientation=vertical]:h-4" />
      <Breadcrumb aria-label={t('topbar.breadcrumb')}>
        <BreadcrumbList className="gap-1 text-control sm:gap-1">
          <BreadcrumbItem>
            <TenantSwitcher
              tenants={tenants}
              current={tenant}
              {...(onSelectTenant ? { onSelect: onSelectTenant } : {})}
            />
          </BreadcrumbItem>
          {project?.current && (
            <>
              <BreadcrumbSeparator className="text-border [&>svg]:size-3.5">/</BreadcrumbSeparator>
              <BreadcrumbItem>
                <ProjectSwitcher
                  projects={project.projects}
                  current={project.current}
                  onSelect={project.onSelect}
                  onShowAll={project.onShowAll}
                />
              </BreadcrumbItem>
            </>
          )}
          {crumbs.map((crumb, index) => (
            <Fragment key={index}>
              <BreadcrumbSeparator className="text-border [&>svg]:size-3.5">/</BreadcrumbSeparator>
              <BreadcrumbItem>
                {index === crumbs.length - 1 ? (
                  <BreadcrumbPage className={cn('font-medium', crumb.mono && 'font-mono text-xs')}>
                    {crumb.label}
                  </BreadcrumbPage>
                ) : (
                  <span className={cn('text-muted-foreground', crumb.mono && 'font-mono text-xs')}>
                    {crumb.label}
                  </span>
                )}
              </BreadcrumbItem>
            </Fragment>
          ))}
        </BreadcrumbList>
      </Breadcrumb>

      <div className="ml-auto flex items-center gap-1.5">
        <Button
          variant="outline"
          size="sm"
          onClick={onOpenPalette}
          className="w-64 justify-start gap-2 bg-surface-1 pr-1.5 font-normal text-muted-foreground shadow-none dark:border-border dark:bg-surface-1"
        >
          <SearchIcon className="size-3.5" />
          <span className="flex-1 text-left">{t('topbar.search')}</span>
          <KbdGroup>
            <Kbd>{mod}</Kbd>
            <Kbd>K</Kbd>
          </KbdGroup>
        </Button>

        <Tooltip>
          <TooltipTrigger asChild>
            <Button
              variant={agentsOpen ? 'agent' : 'ghost'}
              size="sm"
              onClick={onToggleAgents}
              aria-pressed={agentsOpen}
              className={cn('gap-1.5 pr-1.5', !agentsOpen && 'text-agent-text')}
            >
              <SparklesIcon className="size-3.5" />
              {t('topbar.agents')}
              <span className="inline-flex h-4 min-w-4 items-center justify-center gap-1 rounded-full bg-agent-subtle px-1 font-mono text-2xs text-agent-text">
                <span className="relative inline-flex size-1.5 rounded-full bg-agent" aria-hidden>
                  <span className="absolute inset-0 animate-pulse-dot rounded-full bg-agent motion-reduce:hidden" />
                </span>
                {agentsOnline}
              </span>
              <KbdGroup className="ml-0.5">
                <Kbd>{mod}</Kbd>
                <Kbd>J</Kbd>
              </KbdGroup>
            </Button>
          </TooltipTrigger>
          <TooltipContent>{t('topbar.agentsConnected', { count: agentsOnline })}</TooltipContent>
        </Tooltip>

        <Separator orientation="vertical" className="mx-0.5 data-[orientation=vertical]:h-4" />
        <NotificationsMenu
          notifications={notifications}
          now={now}
          {...(onMarkAllRead ? { onMarkAllRead } : {})}
        />
        <UserMenu
          user={user}
          {...(onSignOut ? { onSignOut } : {})}
          {...(onOpenProfile ? { onOpenProfile } : {})}
          {...(onOpenPreferences ? { onOpenPreferences } : {})}
          {...(onOpenApiDocs ? { onOpenApiDocs } : {})}
        />
      </div>
    </header>
  );
}
