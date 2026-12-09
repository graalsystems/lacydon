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
import { useState } from 'react';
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
import { NAV_GROUPS, type NavItem, type NavItemId, type NavScope } from './nav';

const MODE_ICONS = { dark: MoonIcon, light: SunIcon, system: MonitorIcon } as const;

export type PaletteRecent = { id: string; label: string; hint: string };

/**
 * Cibles réelles de la palette, posées par la coquille des routes (`ConsoleShell`). Absentes (design
 * lab), la palette garde son rendu de maquette ; présentes, **chaque entrée affichée mène quelque
 * part** et une entrée sans écran n'est pas affichée.
 */
export type PaletteRouting = {
  hrefFor: (id: NavItemId) => string | undefined;
  onNavigate: (href: string) => void;
  newProjectHref?: string;
  newJobHref?: string;
  newWorkflowHref?: string;
  editorHref?: string;
  projects?: { id: string; name: string; href: string }[];
  /** Recherche globale (ADR 0043) : l'écran `/$tenant/search?q=` du terme saisi dans la palette. */
  searchHref?: (query: string) => string;
  /** Documentation interactive de l'API (D3, 2026-10-27) : l'écran `/$tenant/api-docs`. */
  apiDocsHref?: string;
  /** Projet ouvert et organisation : ils titrent les deux groupes de navigation (« Projet · <nom> »). */
  projectName?: string;
  tenantName?: string;
};

/** Palette ⌘K (cmdk) : suggestions, navigation, projets, récents, agents, apparence. */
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
  /** Mode choisi (clair / sombre / système) : la direction visuelle n'est pas un choix. */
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
  // Maquette (design lab) : la sélection historique. Application : toutes les entrées routées.
  const shown = (item: NavItem) =>
    routing
      ? routing.hrefFor(item.id) !== undefined
      : ['jobs', 'workflows', 'buckets', 'catalog', 'sql', 'experiments', 'tokens'].includes(item.id);
  // Comme la barre latérale : les entrées du projet ouvert, puis celles de l'organisation, chacune sous son nom.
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
            {/* Toujours montrée, quel que soit le filtre de cmdk : c'est la sortie vers la recherche serveur. */}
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
              <CommandItem onSelect={go(routing.newJobHref)} data-testid="palette-new-job">
                <PlusIcon />
                {t('palette.newJob')}
              </CommandItem>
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
            section.items.length > 0 && (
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
        {/* Les récents n'existent qu'en maquette : aucune entrée inerte dans l'application. */}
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
