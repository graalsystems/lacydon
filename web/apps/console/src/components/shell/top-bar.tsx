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
import { HiddenSteps } from './hidden-steps';
import { NotificationsMenu } from './notifications-menu';
import { ProjectSwitcher } from './project-switcher';
import { TenantSwitcher } from './tenant-switcher';
import type { AppNotification, Crumb, CurrentUser, ProjectSwitch, Tenant } from './types';
import { usePathFit } from './use-path-fit';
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

const SEPARATOR = 'text-border group-data-squeeze/path:hidden [&>svg]:size-3.5';
const FOLDED =
  'group-data-[fold=1]/path:hidden group-data-[fold=2]/path:hidden group-data-[fold=3]/path:hidden';
const ELLIPSIS = 'hidden group-data-cut/path:inline-flex';
const ELLIPSIS_FOLDED =
  'group-data-[fold=1]/path:inline-flex group-data-[fold=2]/path:inline-flex group-data-[fold=3]/path:inline-flex';

/**
 * Top bar: breadcrumb (tenant ▾ / …), ⌘K, Agents ⌘J, notifications, user menu.
 *
 * One row at every width. The controls on the right shrink with the BAR (container queries: the sidebar
 * takes part of the window); the path folds when its names do not fit (`usePathFit`).
 */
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
  const { ref: pathRef, isCut } = usePathFit();
  const middle = crumbs.length > 1;
  return (
    // The query container is a wrapper: the header's own spacing depends on it too.
    <div className="@container shrink-0">
      <header className="rule-aurora flex h-12 items-center gap-2 border-b bg-background px-2.5 @max-xl:gap-1">
        <SidebarTrigger className="text-muted-foreground" />
        <Separator
          orientation="vertical"
          className="mx-0.5 data-[orientation=vertical]:h-4 @max-xl:hidden data-vertical:self-center"
        />
        <Breadcrumb ref={pathRef} aria-label={t('topbar.breadcrumb')} className="group/path min-w-0 flex-1">
          <BreadcrumbList className="flex-nowrap gap-1 text-control whitespace-nowrap sm:gap-1">
            <BreadcrumbItem className="shrink-0">
              <TenantSwitcher
                tenants={tenants}
                current={tenant}
                compact={Boolean(project?.current) || crumbs.length > 0}
                {...(onSelectTenant ? { onSelect: onSelectTenant } : {})}
              />
            </BreadcrumbItem>
            {project?.current && (
              <>
                <BreadcrumbSeparator className={SEPARATOR}>/</BreadcrumbSeparator>
                <BreadcrumbItem
                  className={cn(
                    'shrink-0',
                    crumbs.length === 0 && 'group-data-[fold=3]/path:min-w-0 group-data-[fold=3]/path:shrink',
                  )}
                >
                  <ProjectSwitcher
                    compact={crumbs.length > 0}
                    projects={project.projects}
                    current={project.current}
                    onSelect={project.onSelect}
                    onShowAll={project.onShowAll}
                  />
                </BreadcrumbItem>
              </>
            )}
            {crumbs.slice(0, -1).map((crumb, index) => (
              <Fragment key={index}>
                <BreadcrumbSeparator className={cn(SEPARATOR, FOLDED)}>/</BreadcrumbSeparator>
                <BreadcrumbItem className={cn('shrink-0', FOLDED)}>
                  <span className={cn('text-muted-foreground', crumb.mono && 'font-mono text-xs')}>
                    {crumb.label}
                  </span>
                </BreadcrumbItem>
              </Fragment>
            ))}
            {crumbs.length > 0 && (
              <>
                {/* The "…" stands for the folded steps, or holds the full text of a cut last one. */}
                <BreadcrumbSeparator className={cn(SEPARATOR, ELLIPSIS, middle && ELLIPSIS_FOLDED)}>
                  /
                </BreadcrumbSeparator>
                <BreadcrumbItem className={cn('shrink-0', ELLIPSIS, middle && ELLIPSIS_FOLDED)}>
                  <HiddenSteps crumbs={crumbs} isCut={isCut} />
                </BreadcrumbItem>
                <BreadcrumbSeparator className={SEPARATOR}>/</BreadcrumbSeparator>
                <BreadcrumbItem className="shrink-0 group-data-[fold=3]/path:min-w-0 group-data-[fold=3]/path:shrink">
                  <BreadcrumbPage
                    className={cn(
                      'font-medium group-data-[fold=3]/path:block group-data-[fold=3]/path:truncate',
                      crumbs.at(-1)?.mono && 'font-mono text-xs',
                    )}
                  >
                    {crumbs.at(-1)?.label}
                  </BreadcrumbPage>
                </BreadcrumbItem>
              </>
            )}
          </BreadcrumbList>
        </Breadcrumb>

        <div className="ml-auto flex shrink-0 items-center gap-1.5 @max-xl:gap-0.5">
          <Button
            variant="outline"
            size="sm"
            onClick={onOpenPalette}
            className="w-64 justify-start gap-2 bg-surface-1 pr-1.5 font-normal text-muted-foreground shadow-none @max-4xl:relative @max-4xl:w-7 @max-4xl:justify-center @max-4xl:px-0 dark:border-border dark:bg-surface-1"
          >
            <SearchIcon className="size-3.5" />
            <span className="flex-1 text-left @max-4xl:sr-only">{t('topbar.search')}</span>
            <KbdGroup className="@max-4xl:hidden">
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
                className={cn(
                  'gap-1.5 pr-1.5 @max-4xl:relative @max-4xl:px-1',
                  !agentsOpen && 'text-agent-text',
                )}
              >
                <SparklesIcon className="size-3.5" />
                <span className="@max-4xl:sr-only">{t('topbar.agents')}</span>
                <span className="inline-flex h-4 min-w-4 items-center justify-center gap-1 rounded-full bg-agent-subtle px-1 font-mono text-2xs text-agent-text">
                  <span className="relative inline-flex size-1.5 rounded-full bg-agent" aria-hidden>
                    <span className="absolute inset-0 animate-pulse-dot rounded-full bg-agent motion-reduce:hidden" />
                  </span>
                  {agentsOnline}
                </span>
                <KbdGroup className="ml-0.5 @max-4xl:hidden">
                  <Kbd>{mod}</Kbd>
                  <Kbd>J</Kbd>
                </KbdGroup>
              </Button>
            </TooltipTrigger>
            <TooltipContent>{t('topbar.agentsConnected', { count: agentsOnline })}</TooltipContent>
          </Tooltip>

          <Separator
            orientation="vertical"
            className="mx-0.5 data-[orientation=vertical]:h-4 @max-xl:hidden data-vertical:self-center"
          />
          <NotificationsMenu
            tenantId={tenant.id}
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
    </div>
  );
}
