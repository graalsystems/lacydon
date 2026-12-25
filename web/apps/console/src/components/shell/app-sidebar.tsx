// SPDX-License-Identifier: Apache-2.0
import { Link } from '@tanstack/react-router';
import {
  CheckIcon,
  ChevronsUpDownIcon,
  CornerDownRightIcon,
  FolderKanbanIcon,
  PanelLeftCloseIcon,
  PanelLeftOpenIcon,
  type LucideIcon,
} from 'lucide-react';
import { Fragment, useState, type ReactNode } from 'react';
import { useTranslation } from 'react-i18next';
import { Sigle, Wordmark } from '@/components/brand/logo';
import { isPlainDirection } from '@/features/branding/deployment-theme';
import {
  DropdownMenu,
  DropdownMenuContent,
  DropdownMenuItem,
  DropdownMenuLabel,
  DropdownMenuSeparator,
  DropdownMenuTrigger,
} from '@/components/ui/dropdown-menu';
import {
  Sidebar,
  SidebarContent,
  SidebarFooter,
  SidebarGroup,
  SidebarGroupContent,
  SidebarGroupLabel,
  SidebarHeader,
  SidebarMenu,
  SidebarMenuBadge,
  SidebarMenuButton,
  SidebarMenuItem,
  SidebarSeparator,
  useSidebar,
} from '@/components/ui/sidebar';
import { Tooltip, TooltipContent, TooltipTrigger } from '@/components/ui/tooltip';
import { DEFAULT_PROJECT_COLOR, isProjectColor, projectColorTone } from '@/lib/project-colors';
import { cn } from '@/lib/utils';
import { navGroupsOf, type ContributedNavEntry, type NavGroup, type NavItem, type NavItemId } from './nav';
import { TenantAvatar } from './tenant-switcher';
import type { ProjectSwitch, Tenant } from './types';

/** White labeling of a tenant (F9.11, `GET /style`): name and logo in place of graal's. */
export type SidebarBrand = { name?: string | undefined; logoUrl?: string | undefined };

/**
 * The sidebar header. Without a brand: the graal logo. With a logo: the image (fallback to the
 * graal brand if it does not load); with a name: the name, next to the emblem or logo.
 */
function BrandHeader({ brand, collapsed }: { brand: SidebarBrand | undefined; collapsed: boolean }) {
  const { t } = useTranslation();
  const [failed, setFailed] = useState<string | undefined>(undefined);
  const logo = brand?.logoUrl && failed !== brand.logoUrl ? brand.logoUrl : undefined;
  const name = brand?.name;
  if (!logo && !name)
    return collapsed ? <Sigle className="h-4" /> : <Wordmark withTagline className="h-9 text-foreground" />;
  const mark = logo ? (
    <img
      src={logo}
      alt={name ?? t('branding.logoAlt')}
      className={collapsed ? 'h-5 w-5 object-contain' : 'h-6 max-w-24 object-contain'}
      referrerPolicy="no-referrer"
      onError={() => setFailed(logo)}
      data-testid="brand-logo"
    />
  ) : (
    <Sigle className="h-4" />
  );
  if (collapsed || !name) return logo ? mark : <Wordmark withTagline className="h-9 text-foreground" />;
  return (
    <span className="inline-flex min-w-0 items-center gap-2" data-testid="brand-header">
      {mark}
      <span className="truncate text-sm font-semibold text-foreground" data-testid="brand-name">
        {name}
      </span>
    </span>
  );
}

type EntryProps = {
  /** Entry of the open "Project" block: hover and active state in the accent hue (rule 22). */
  inProject?: boolean;
  activeItem: NavItemId | undefined;
  badges: Partial<Record<NavItemId, number>>;
  hrefFor: ((id: NavItemId) => string | undefined) | undefined;
  guard: ((item: NavItem, node: ReactNode) => ReactNode) | undefined;
};

/** A line of the sidebar: a routed link if it has a target, otherwise a mockup button. */
function SidebarEntry({
  item,
  label,
  href,
  active,
  inert,
  badge,
  inProject,
}: {
  item: { icon: LucideIcon; agent?: boolean | undefined };
  label: string;
  href: string | undefined;
  active: boolean;
  /** Without a target in the application: the button is disabled (the design lab leaves it enabled). */
  inert?: boolean;
  badge?: number | undefined;
  inProject?: boolean | undefined;
}) {
  return (
    <SidebarMenuItem
      // Project block: the active entry thickens the block's accent bar (4 px of `signal-text` laid over the
      // 2 px line, `PROJECT_TRACK`). On the <li>: the button is `overflow-hidden`.
      className={cn(
        inProject &&
          active &&
          'before:absolute before:inset-y-0 before:-left-[3px] before:w-1 before:rounded-full before:bg-signal-text group-data-[collapsible=icon]:before:hidden',
      )}
    >
      <SidebarMenuButton
        isActive={active}
        tooltip={label}
        className={cn(
          'relative h-8',
          inProject
            ? // Open project: accent background at 20% (30% in dark) on the already tinted block, weight 600; the
              // text stays `foreground` (`signal-text` would drop under 4.5:1 on this background in light).
              isPlainDirection()
              ? // "Flat" console (Diametral): hover and active entry in gray, like the Agentic Platform;
                // only the 4 px bar keeps the accent (the active background is set by app.css).
                'pl-1.5 hover:bg-sidebar-accent data-active:font-semibold'
              : 'pl-1.5 hover:bg-signal/10 data-active:bg-signal/20 data-active:font-semibold dark:data-active:bg-signal/30'
            : // Organization: 2 px accent edge on the left (DA-2 decision), in `signal-text` — 4.5:1 at
              // least on the bar in both modes (contrast.test).
              'data-active:before:absolute data-active:before:inset-y-1.5 data-active:before:left-0 data-active:before:w-0.5 data-active:before:rounded-full data-active:before:bg-signal-text',
        )}
        {...(href ? { asChild: true } : { disabled: inert })}
      >
        {href ? (
          <Link to={href}>
            <item.icon className={cn(item.agent && 'text-agent')} />
            <span>{label}</span>
          </Link>
        ) : (
          <>
            <item.icon className={cn(item.agent && 'text-agent')} />
            <span>{label}</span>
          </>
        )}
      </SidebarMenuButton>
      {badge !== undefined && (
        <SidebarMenuBadge className="font-mono text-2xs text-muted-foreground">{badge}</SidebarMenuBadge>
      )}
    </SidebarMenuItem>
  );
}

/** An entry of the core: a routed link if it has a target, otherwise (design lab only) a mockup button. */
function NavEntry({ item, inProject, activeItem, badges, hrefFor, guard }: EntryProps & { item: NavItem }) {
  const { t } = useTranslation();
  const entry = (
    <SidebarEntry
      item={item}
      label={t(`nav.items.${item.id}`)}
      href={hrefFor?.(item.id)}
      active={item.id === activeItem}
      inert={hrefFor !== undefined}
      badge={badges[item.id]}
      inProject={inProject}
    />
  );
  return (item.permission || item.scope) && guard ? <>{guard(item, entry)}</> : entry;
}

function NavEntries({
  group,
  contributed = [],
  ...props
}: EntryProps & { group: NavGroup; contributed?: readonly ContributedNavEntry[] }) {
  return (
    <SidebarMenu className="gap-px">
      {group.items.map((item) => (
        <Fragment key={item.id}>
          <NavEntry item={item} {...props} />
        </Fragment>
      ))}
      {contributed
        .filter((entry) => entry.group === group.id)
        .map((entry) => (
          <Fragment key={entry.key}>
            {entry.gate(
              <SidebarEntry item={entry} label={entry.label} href={entry.href} active={entry.active} />,
            )}
          </Fragment>
        ))}
    </SidebarMenu>
  );
}

/**
 * Scope label ("PROJECT", "ORGANISATION"): the grammar of group labels (mono, capitals).
 * Without the night direction (`<html data-direction="plain">`, Diametral theme), group labels
 * lose the mono: this one too.
 */
const SCOPE_CAPTION =
  'block font-mono text-caption text-muted-foreground uppercase [[data-direction=plain]_&]:font-without';

/**
 * Open "Project" block (Vincent's feedback of 2026-11-05: contrast too low in prod). Background tinted with
 * the accent at 10% (`bg-signal/10` = Tailwind `color-mix` on `--color-signal`, no written value),
 * `signal` border, `rounded-xl` corners. The AA contrast of the texts laid on it is measured by
 * `e2e/project-context.spec.ts`, in both modes. Collapsed: the border fades, the tint stays.
 */
const PROJECT_OPEN_FRAME =
  'rounded-xl border border-signal bg-signal/10 px-0.5 py-1 dark:bg-signal/14 group-data-[collapsible=icon]:border-transparent group-data-[collapsible=icon]:p-0';
/**
 * Outside a project (and design lab): the neutral frame, nothing there suggests an open project. It is also
 * the frame of the open project in a "flat" console (a theme that does not inherit from graal-night,
 * Diametral): neutral background
 * and border, like the Agentic Platform sidebar; only the active entry carries the accent there.
 */
const PROJECT_CLOSED_FRAME =
  'rounded-xl border border-sidebar-border bg-surface-1 p-0.5 group-data-[collapsible=icon]:border-transparent group-data-[collapsible=icon]:bg-transparent group-data-[collapsible=icon]:p-0';
/**
 * 2 px vertical accent bar over the whole height of the open project entries; collapsed, it fades.
 * 6 px indent (4 + 2), entries stuck to the line and indented by 6 px instead of 8 (`NavEntry`): with 8 px
 * more, "Document assistant" is truncated (checked by `e2e/project-context.spec.ts`).
 */
const PROJECT_TRACK =
  'ml-1 border-l-2 border-signal group-data-[collapsible=icon]:ml-0 group-data-[collapsible=icon]:border-l-0';
/** The same line, neutral, in a "flat" console. */
const PLAIN_PROJECT_TRACK =
  'ml-1 border-l-2 border-sidebar-border group-data-[collapsible=icon]:ml-0 group-data-[collapsible=icon]:border-l-0';

/**
 * Chip of the project color (`badge`, palette of `lib/project-colors.ts`, tokens only). Decorative:
 * the project name is always written next to it. Contrast ≥ 3:1 on the open block, measured by
 * `e2e/project-overview.spec.ts` in both modes.
 */
export function ProjectColorDot({
  badge,
  testId,
  className,
}: {
  badge: string | undefined;
  testId?: string;
  className?: string;
}) {
  return (
    <span
      aria-hidden
      className={cn('size-2 shrink-0 rounded-full', projectColorTone(badge), className)}
      data-project-color={isProjectColor(badge) ? badge : DEFAULT_PROJECT_COLOR}
      {...(testId ? { 'data-testid': testId } : {})}
    />
  );
}

/** The entries shown by the preview: the first three of the "Project" block, the first one active. */
const PREVIEW_ENTRIES = 3;

/**
 * Preview of the open "Project" block, for choosing a project's color (project settings). Same
 * classes as the sidebar, but the mode is EXPLICIT (`mode`) and no `dark:` variant is
 * used: the light preview is placed under `data-mode="light"` (which redeclares every token) in the middle
 * of a dark page, where a `dark:` variant would still apply. Static: neither link nor menu.
 */
export function ProjectBlockPreview({
  name,
  badge,
  mode,
  testId,
}: {
  name: string;
  badge: string | undefined;
  mode: 'light' | 'dark';
  testId?: string;
}) {
  const { t } = useTranslation();
  const entries = navGroupsOf('project')
    .flatMap((group) => group.items)
    .slice(0, PREVIEW_ENTRIES);
  return (
    <div
      className="w-60 rounded-xl border border-sidebar-border bg-sidebar p-1.5 text-sidebar-foreground"
      {...(mode === 'light' ? { 'data-mode': 'light' } : {})}
      data-preview-mode={mode}
      {...(testId ? { 'data-testid': testId } : {})}
    >
      <div
        className={cn(
          'rounded-xl border border-signal px-0.5 py-1',
          mode === 'dark' ? 'bg-signal/14' : 'bg-signal/10',
        )}
        data-testid={testId ? `${testId}-frame` : undefined}
      >
        <div className="flex h-12 items-center gap-2 px-2 [&>svg]:size-4 [&>svg]:shrink-0">
          <FolderKanbanIcon className="text-signal-text" aria-hidden />
          <span className="grid min-w-0 flex-1 gap-0.5 leading-tight">
            <span className={cn(SCOPE_CAPTION, 'font-semibold text-signal-text')}>
              {t('nav.project.caption')}
            </span>
            <span className="flex min-w-0 items-center gap-1.5">
              <ProjectColorDot badge={badge} {...(testId ? { testId: `${testId}-dot` } : {})} />
              <span className="truncate text-body font-semibold text-foreground">{name}</span>
            </span>
          </span>
          <ChevronsUpDownIcon className="ml-auto text-muted-foreground" aria-hidden />
        </div>
        <ul className="ml-1 flex flex-col gap-px border-l-2 border-signal">
          {entries.map((item, index) => (
            <li
              key={item.id}
              className={cn(
                'relative',
                index === 0 &&
                  'before:absolute before:inset-y-0 before:-left-[3px] before:w-1 before:rounded-full before:bg-signal-text',
              )}
            >
              {/* `data-slot` + `data-active`: the rules of `styles/app.css` (monospace, fill of the active entry)
                  apply as in the real sidebar. */}
              <span
                data-slot="sidebar-menu-button"
                data-active={index === 0 ? 'true' : undefined}
                className={cn(
                  'flex h-8 items-center gap-2 rounded-md pr-2 pl-1.5 text-control [&>svg]:size-4 [&>svg]:shrink-0',
                  index === 0 && 'font-semibold [&>svg]:text-signal-text',
                )}
              >
                <item.icon aria-hidden />
                <span className="truncate">{t(`nav.items.${item.id}`)}</span>
              </span>
            </li>
          ))}
        </ul>
      </div>
    </div>
  );
}

/**
 * Header of the "Project" block: the open project (or "Choose a project") and its selector. Collapsed, only
 * the icon remains, and the tooltip names the project. Choosing a project changes the URL (the shell keeps
 * the section); "All projects" leaves the project. Without `project` (design lab): static header.
 */
function ProjectHeader({ project, collapsed }: { project: ProjectSwitch | undefined; collapsed: boolean }) {
  const { t } = useTranslation();
  const current = project?.current;
  // "Flat" console: neither the icon nor the label takes the accent.
  const accent = Boolean(current) && !isPlainDirection();
  const body = (
    <>
      <FolderKanbanIcon className={accent ? 'text-signal-text' : 'text-muted-foreground'} />
      {/*
       * Collapsed: the label is hidden (otherwise its first letter sticks out of the icon),
       * the tooltip names the project.
       */}
      <span className="grid min-w-0 flex-1 gap-0.5 leading-tight group-data-[collapsible=icon]:hidden">
        <span
          className={cn(SCOPE_CAPTION, current && 'font-semibold', accent && 'text-signal-text')}
          data-testid="sidebar-project-caption"
        >
          {t('nav.project.caption')}
        </span>
        <span className="flex min-w-0 items-center gap-1.5">
          {current && <ProjectColorDot badge={current.badge} testId="sidebar-project-color" />}
          <span
            className={cn(
              'truncate',
              current ? 'text-body font-semibold text-foreground' : 'text-muted-foreground',
            )}
            data-testid="sidebar-project-name"
          >
            {current?.name ?? t('nav.project.choose')}
          </span>
        </span>
      </span>
      {project && (
        <ChevronsUpDownIcon className="ml-auto text-muted-foreground group-data-[collapsible=icon]:hidden" />
      )}
    </>
  );
  if (!project) {
    return (
      <div className="flex h-11 items-center gap-2 px-2 group-data-[collapsible=icon]:justify-center group-data-[collapsible=icon]:px-0 [&>svg]:size-4 [&>svg]:shrink-0">
        {body}
      </div>
    );
  }
  return (
    <SidebarMenu>
      <SidebarMenuItem>
        <DropdownMenu>
          <Tooltip>
            <TooltipTrigger asChild>
              <DropdownMenuTrigger asChild>
                <SidebarMenuButton
                  className={cn(
                    current && !isPlainDirection()
                      ? 'h-12 hover:bg-signal/10 data-[state=open]:bg-signal/10'
                      : current
                        ? 'h-12 data-[state=open]:bg-sidebar-accent'
                        : 'h-11 data-[state=open]:bg-sidebar-accent',
                  )}
                  aria-label={
                    current ? t('nav.project.switch', { name: current.name }) : t('nav.project.choose')
                  }
                  data-testid="sidebar-project-switcher"
                >
                  {body}
                </SidebarMenuButton>
              </DropdownMenuTrigger>
            </TooltipTrigger>
            <TooltipContent side="right" hidden={!collapsed}>
              {current?.name ?? t('nav.project.choose')}
            </TooltipContent>
          </Tooltip>
          <DropdownMenuContent align="start" side={collapsed ? 'right' : 'bottom'} className="w-60">
            <DropdownMenuLabel>{t('topbar.project')}</DropdownMenuLabel>
            {project.projects.map((choice) => (
              <DropdownMenuItem key={choice.id} onSelect={() => project.onSelect(choice)}>
                <ProjectColorDot badge={choice.badge} />
                <span className="flex-1 truncate">{choice.name}</span>
                {choice.id === current?.id && <CheckIcon className="text-signal-text" />}
              </DropdownMenuItem>
            ))}
            {project.projects.length > 0 && <DropdownMenuSeparator />}
            <DropdownMenuItem onSelect={project.onShowAll}>
              <FolderKanbanIcon />
              {t('topbar.allProjects')}
            </DropdownMenuItem>
          </DropdownMenuContent>
        </DropdownMenu>
      </SidebarMenuItem>
    </SidebarMenu>
  );
}

/**
 * Sidebar: 240 px expanded, 52 px collapsed (⌘B). Two scopes (Vincent's feedback of 2026-11-04,
 * "it is hard to see that we are in a project"):
 *   - at the top, the **Project** block, framed: the open project, its selector, then ITS entries (overview,
 *     jobs, workflows…). Without an open project, it says so, offers to choose one or to
 *     resume the last one opened, and does not list the project entries;
 *   - below, the **Organisation**, under the tenant name: its projects, its data, its settings.
 * The scopes come from `nav.ts` (`NavGroup.scope`); `nav-targets.test.ts` checks that they tell the truth.
 */
export function AppSidebar({
  activeItem,
  badges = {},
  hrefFor,
  brand,
  guard,
  tenant,
  project,
  contributed,
}: {
  /** Entries of the add-on modules, after those of the core in their group. */
  contributed?: readonly ContributedNavEntry[] | undefined;
  brand?: SidebarBrand;
  activeItem?: NavItemId | undefined;
  badges?: Partial<Record<NavItemId, number>> | undefined;
  /**
   * Target of each entry. Screens arrive one by one (J3): an entry without a target stays an
   * inert button rather than a dead link. The design lab passes none — its rendering is unchanged.
   */
  hrefFor?: (id: NavItemId) => string | undefined;
  /**
   * Lot L08: guard of an entry that carries `permission` (`Can mode="hide"` on the tenant, set by
   * `ConsoleShell`) or `scope` (ADR 0089). Absent (design lab): all entries are displayed, rendering unchanged.
   */
  guard?: (item: NavItem, node: ReactNode) => ReactNode;
  /** The organization (the tenant of the URL): its name heads the tenant entries. */
  tenant: Tenant;
  /** Tenant projects and open project: they feed the "Project" block. */
  project?: ProjectSwitch | undefined;
}) {
  const { t } = useTranslation();
  const { state, toggleSidebar } = useSidebar();
  const collapsed = state === 'collapsed';
  // Deployment theme without the night direction (Diametral): neutral Project block.
  const plain = isPlainDirection();
  const entry: EntryProps = { activeItem, badges, hrefFor, guard };
  const current = project?.current;

  // role="navigation": the shadcn container is a <div>; without it, the sidebar is not
  // a navigation landmark for a screen reader.
  return (
    <Sidebar
      collapsible="icon"
      className="group-data-[side=left]:border-sidebar-border"
      role="navigation"
      aria-label={t('nav.label')}
    >
      <SidebarHeader className="h-12 justify-center border-b px-3 group-data-[collapsible=icon]:px-2">
        <div className="flex items-center gap-2 group-data-[collapsible=icon]:justify-center">
          <BrandHeader brand={brand} collapsed={collapsed} />
        </div>
      </SidebarHeader>

      <SidebarContent className="gap-0 pt-2">
        {/* Project block: open, tinted with the accent and bordered `signal` (neutral in a "flat" console); outside a
            project, neutral frame. Collapsed, the border fades. */}
        <SidebarGroup className="px-1.5 py-1">
          <div
            role="group"
            aria-label={current ? t('nav.project.group', { name: current.name }) : t('nav.project.caption')}
            data-testid="sidebar-project"
            data-project-open={current ? 'true' : 'false'}
            data-project-frame={current && !plain ? 'accent' : 'neutral'}
            className={current && !plain ? PROJECT_OPEN_FRAME : PROJECT_CLOSED_FRAME}
          >
            <ProjectHeader project={project} collapsed={collapsed} />
            {project && !current ? (
              // Outside a project, the project entries are NOT listed: they would silently reopen the
              // last project (`ProjectResolver`). We say so, and offer to resume it; the ⌘K palette
              // keeps these entries ("Project" group), for those who look for them by name.
              <>
                <p className="px-2 pb-1.5 text-xs text-muted-foreground group-data-[collapsible=icon]:hidden">
                  {project.projects.length === 0
                    ? t('nav.project.noneEmpty')
                    : project.resume
                      ? t('nav.project.noneResume')
                      : t('nav.project.none')}
                </p>
                {project.resume && (
                  <SidebarMenu>
                    <SidebarMenuItem>
                      <SidebarMenuButton
                        asChild
                        tooltip={t('nav.project.resume', { name: project.resume.name })}
                        className="h-8"
                      >
                        <Link
                          to={project.resume.href}
                          aria-label={t('nav.project.resume', { name: project.resume.name })}
                          data-testid="sidebar-project-resume"
                        >
                          <CornerDownRightIcon />
                          <span>{project.resume.name}</span>
                        </Link>
                      </SidebarMenuButton>
                    </SidebarMenuItem>
                  </SidebarMenu>
                )}
              </>
            ) : (
              <div
                className={cn(current && (plain ? PLAIN_PROJECT_TRACK : PROJECT_TRACK))}
                data-testid="sidebar-project-entries"
              >
                {navGroupsOf('project').map((group) => (
                  <NavEntries key={group.id} group={group} {...entry} inProject={Boolean(current)} />
                ))}
              </div>
            )}
          </div>
        </SidebarGroup>

        <SidebarSeparator className="mx-3 my-1 group-data-[collapsible=icon]:mx-2" />

        {/* Organization: the tenant name, then its groups (labels in capitals, as before). */}
        <div role="group" aria-label={t('nav.organisation.group', { name: tenant.name })}>
          <div
            className="flex h-11 items-center gap-2 px-4 group-data-[collapsible=icon]:hidden"
            data-testid="sidebar-organisation"
          >
            <TenantAvatar name={tenant.name} />
            <span className="grid min-w-0 leading-tight">
              <span className={SCOPE_CAPTION}>{t('nav.organisation.caption')}</span>
              <span className="truncate text-control font-medium text-foreground">{tenant.name}</span>
            </span>
          </div>
          {navGroupsOf('organisation').map((group) => (
            <SidebarGroup key={group.id} className="py-1">
              {group.labelled !== false && (
                <SidebarGroupLabel>{t(`nav.groups.${group.id}`)}</SidebarGroupLabel>
              )}
              <SidebarGroupContent>
                <NavEntries group={group} {...entry} {...(contributed ? { contributed } : {})} />
              </SidebarGroupContent>
            </SidebarGroup>
          ))}
        </div>
      </SidebarContent>

      <SidebarFooter className="px-2 pb-3">
        <SidebarMenu>
          <SidebarMenuItem>
            <SidebarMenuButton
              onClick={toggleSidebar}
              tooltip={t('nav.expand')}
              className="text-muted-foreground"
              aria-label={collapsed ? t('nav.expand') : t('nav.collapse')}
            >
              {collapsed ? <PanelLeftOpenIcon /> : <PanelLeftCloseIcon />}
              {/* Short label: "Collapse sidebar" in French came out truncated (Geist Mono, 240 px). */}
              <span>{t('nav.collapseShort')}</span>
            </SidebarMenuButton>
          </SidebarMenuItem>
        </SidebarMenu>
      </SidebarFooter>
    </Sidebar>
  );
}
