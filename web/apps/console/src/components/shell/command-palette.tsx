// SPDX-License-Identifier: Apache-2.0
import {
  BlocksIcon,
  BookOpenIcon,
  CheckIcon,
  FolderKanbanIcon,
  HistoryIcon,
  MonitorIcon,
  MoonIcon,
  PlayIcon,
  PlusIcon,
  SearchIcon,
  SparklesIcon,
  SunIcon,
} from 'lucide-react';
import { Fragment, useState } from 'react';
import { useTranslation } from 'react-i18next';
import {
  CommandDialog,
  CommandEmpty,
  CommandGroup,
  CommandInput,
  CommandItem,
  CommandList,
  CommandSeparator,
  CommandShortcut,
} from '@/components/ui/command';
import { Kbd } from '@/components/ui/kbd';
import { modKey } from '@/lib/use-hotkey';
import { MODE_PREFERENCES, type ModePreference } from '@/theme/mode-preference';
import { NAV_GROUPS, type ContributedNavEntry, type NavItem, type NavItemId, type NavScope } from './nav';
import { Can, type PermissionRule } from '@/components/patterns';
import type { ReactNode } from 'react';

const MODE_ICONS = { dark: MoonIcon, light: SunIcon, system: MonitorIcon } as const;

export type PaletteRecent = { id: string; label: string; hint: string };

/**
 * Real targets of the palette, set by the route shell (`ConsoleShell`). Absent (design
 * lab), the palette keeps its mockup rendering; present, **every displayed entry leads
 * somewhere** and an entry without a screen is not displayed.
 */
export type PaletteRouting = {
  hrefFor: (id: NavItemId) => string | undefined;
  onNavigate: (href: string) => void;
  newProjectHref?: string;
  newJobHref?: string;
  /** What creating a job asks: the entry does not exist without it. */
  newJobRule?: PermissionRule;
  newWorkflowHref?: string;
  editorHref?: string;
  projects?: { id: string; name: string; href: string }[];
  /** Global search (ADR 0043): the `/$tenant/search?q=` screen of the term typed in the palette. */
  searchHref?: (query: string) => string;
  /** Interactive API documentation (D3, 2026-10-27): the `/$tenant/api-docs` screen. */
  apiDocsHref?: string;
  /** Entries of the add-on modules, after those of the organisation, in the order of their groups. */
  contributed?: readonly ContributedNavEntry[];
  /** Open project and organization: they title the two navigation groups ("Project · <name>"). */
  projectName?: string;
  tenantName?: string;
};

function NewJob({ rule, children }: { rule: PermissionRule | undefined; children: ReactNode }) {
  return rule ? <Can {...rule}>{children}</Can> : children;
}

/** ⌘K palette (cmdk): suggestions, navigation, projects, recents, agents, appearance. */
export function CommandPalette({
  open,
  onOpenChange,
  suggestedJob,
  recent,
  onOpenAgents,
  modePreference,
  onSelectMode,
  routing,
}: {
  open: boolean;
  onOpenChange: (open: boolean) => void;
  suggestedJob?: string;
  recent: PaletteRecent[];
  onOpenAgents: () => void;
  /** Chosen mode (light / dark / system): the visual direction is not a choice. */
  modePreference: ModePreference;
  onSelectMode: (mode: ModePreference) => void;
  routing?: PaletteRouting;
}) {
  const { t } = useTranslation();
  const mod = modKey();
  const [typed, setTyped] = useState('');
  const run = (action: () => void) => () => {
    action();
    setTyped('');
    onOpenChange(false);
  };
  const go = (href: string) => run(() => routing?.onNavigate(href));
  // Mockup (design lab): the historical selection. Application: all routed entries.
  const shown = (item: NavItem) =>
    routing
      ? routing.hrefFor(item.id) !== undefined
      : ['jobs', 'workflows', 'buckets', 'catalog', 'sql', 'experiments', 'tokens'].includes(item.id);
  // Like the sidebar: the entries of the open project, then those of the organization, each under its name.
  const navSections = (['project', 'organisation'] as const satisfies readonly NavScope[]).map((scope) => ({
    scope,
    heading:
      scope === 'project'
        ? routing?.projectName
          ? t('palette.groups.projectOf', { name: routing.projectName })
          : t('palette.groups.project')
        : routing?.tenantName
          ? t('palette.groups.organisationOf', { name: routing.tenantName })
          : t('palette.groups.organisation'),
    items: NAV_GROUPS.filter((group) => group.scope === scope)
      .flatMap((group) => group.items)
      .filter(shown),
    contributed: NAV_GROUPS.filter((group) => group.scope === scope).flatMap((group) =>
      (routing?.contributed ?? []).filter((entry) => entry.group === group.id),
    ),
  }));

  return (
    <CommandDialog
      open={open}
      onOpenChange={onOpenChange}
      title={t('palette.title')}
      description={t('palette.placeholder')}
      className="shadow-lg sm:max-w-xl"
    >
      <CommandInput placeholder={t('palette.placeholder')} value={typed} onValueChange={setTyped} />
      <CommandList className="max-h-[26rem]">
        <CommandEmpty>{t('palette.empty')}</CommandEmpty>
        {routing?.searchHref && typed.trim() && (
          <CommandGroup forceMount>
            {/* Always shown, whatever the cmdk filter: it is the way out to server search. */}
            <CommandItem
              forceMount
              value={`search ${typed}`}
              onSelect={go(routing.searchHref(typed.trim()))}
              data-testid="palette-search-everywhere"
            >
              <SearchIcon />
              {t('palette.searchEverywhere', { query: typed.trim() })}
            </CommandItem>
          </CommandGroup>
        )}
        {routing ? (
          <CommandGroup heading={t('palette.groups.suggestions')}>
            {routing.newProjectHref && (
              <CommandItem onSelect={go(routing.newProjectHref)} data-testid="palette-new-project">
                <PlusIcon />
                {t('palette.newProject')}
              </CommandItem>
            )}
            {routing.newJobHref && (
              <NewJob rule={routing.newJobRule}>
                <CommandItem onSelect={go(routing.newJobHref)} data-testid="palette-new-job">
                  <PlusIcon />
                  {t('palette.newJob')}
                </CommandItem>
              </NewJob>
            )}
            {routing.newWorkflowHref && (
              <CommandItem onSelect={go(routing.newWorkflowHref)} data-testid="palette-new-workflow">
                <PlusIcon />
                {t('palette.newWorkflow')}
              </CommandItem>
            )}
            {routing.editorHref && (
              <CommandItem onSelect={go(routing.editorHref)} data-testid="palette-open-editor">
                <BlocksIcon />
                {t('palette.openEditor')}
              </CommandItem>
            )}
          </CommandGroup>
        ) : (
          <CommandGroup heading={t('palette.groups.suggestions')}>
            <CommandItem onSelect={run(() => undefined)}>
              <PlusIcon />
              {t('palette.newJob')}
              <CommandShortcut>C</CommandShortcut>
            </CommandItem>
            {suggestedJob && (
              <CommandItem onSelect={run(() => undefined)}>
                <PlayIcon />
                {t('palette.runJob', { name: suggestedJob })}
              </CommandItem>
            )}
            <CommandItem onSelect={run(() => undefined)}>
              <BlocksIcon />
              {t('palette.openEditor')}
            </CommandItem>
          </CommandGroup>
        )}
        <CommandGroup heading={t('palette.groups.agents')}>
          <CommandItem onSelect={run(onOpenAgents)} className="text-agent-text data-selected:text-agent-text">
            <SparklesIcon className="text-agent" />
            {t('palette.connectAgent')}
          </CommandItem>
          <CommandItem onSelect={run(onOpenAgents)}>
            <SparklesIcon className="text-agent" />
            {t('palette.agentActivity')}
            <CommandShortcut>{`${mod} J`}</CommandShortcut>
          </CommandItem>
        </CommandGroup>
        {navSections.map(
          (section) =>
            section.items.length + section.contributed.length > 0 && (
              <CommandGroup key={section.scope} heading={section.heading}>
                {section.items.map((item) => {
                  const href = routing?.hrefFor(item.id);
                  return (
                    <CommandItem
                      key={item.id}
                      onSelect={href ? go(href) : run(() => undefined)}
                      data-testid={`palette-nav-${item.id}`}
                    >
                      <item.icon className={item.agent ? 'text-agent' : undefined} />
                      {t(`nav.items.${item.id}`)}
                    </CommandItem>
                  );
                })}
                {section.contributed.map((entry) => (
                  <Fragment key={entry.key}>
                    {entry.gate(
                      // `value`: two modules may give their entries the same label.
                      <CommandItem
                        value={`${entry.label} ${entry.key}`}
                        onSelect={go(entry.href)}
                        data-testid={`palette-module-${entry.key}`}
                      >
                        <entry.icon />
                        {entry.label}
                      </CommandItem>,
                    )}
                  </Fragment>
                ))}
              </CommandGroup>
            ),
        )}
        {routing?.projects && routing.projects.length > 0 && (
          <CommandGroup heading={t('palette.groups.projects')}>
            {routing.projects.map((project) => (
              <CommandItem
                key={project.id}
                value={`${t('palette.groups.projects')} ${project.name}`}
                onSelect={go(project.href)}
              >
                <FolderKanbanIcon />
                {project.name}
              </CommandItem>
            ))}
          </CommandGroup>
        )}
        {/* Recents only exist in the mockup: no inert entry in the application. */}
        {!routing && (
          <CommandGroup heading={t('palette.groups.recent')}>
            {recent.map((item) => (
              <CommandItem key={item.id} value={`${item.label} ${item.hint}`} onSelect={run(() => undefined)}>
                <HistoryIcon />
                <span className="font-mono text-xs">{item.label}</span>
                <span className="truncate text-xs text-muted-foreground">{item.hint}</span>
              </CommandItem>
            ))}
          </CommandGroup>
        )}
        {routing?.apiDocsHref && (
          <CommandGroup heading={t('palette.groups.help')}>
            <CommandItem onSelect={go(routing.apiDocsHref)} data-testid="palette-api-docs">
              <BookOpenIcon />
              {t('palette.apiDocs')}
            </CommandItem>
          </CommandGroup>
        )}
        <CommandSeparator />
        <CommandGroup heading={t('palette.groups.appearance')}>
          {MODE_PREFERENCES.map((pref) => {
            const Icon = MODE_ICONS[pref];
            return (
              <CommandItem
                key={pref}
                value={`${t('palette.groups.appearance')} ${t(`palette.modes.${pref}`)}`}
                onSelect={run(() => onSelectMode(pref))}
                data-testid={`palette-mode-${pref}`}
              >
                <Icon />
                {t(`palette.modes.${pref}`)}
                {modePreference === pref && (
                  <>
                    <CheckIcon className="ml-auto text-signal-text" aria-hidden />
                    <span className="sr-only">{t('palette.current')}</span>
                  </>
                )}
              </CommandItem>
            );
          })}
        </CommandGroup>
      </CommandList>
      <div className="flex h-9 items-center gap-4 border-t px-3 text-2xs text-muted-foreground">
        <span className="flex items-center gap-1.5">
          <Kbd>↑</Kbd>
          <Kbd>↓</Kbd>
          {t('palette.navigate')}
        </span>
        <span className="flex items-center gap-1.5">
          <Kbd>↵</Kbd>
          {t('palette.select')}
        </span>
        <span className="flex items-center gap-1.5">
          <Kbd>{t('common.escape')}</Kbd>
          {t('palette.dismiss')}
        </span>
      </div>
    </CommandDialog>
  );
}
