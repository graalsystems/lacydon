// SPDX-License-Identifier: Apache-2.0
import { Link } from '@tanstack/react-router';
import {
  CheckIcon,
  ChevronsUpDownIcon,
  CornerDownRightIcon,
  FolderKanbanIcon,
  PanelLeftCloseIcon,
  PanelLeftOpenIcon,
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
import { navGroupsOf, type NavGroup, type NavItem, type NavItemId } from './nav';
import { TenantAvatar } from './tenant-switcher';
import type { ProjectSwitch, Tenant } from './types';

/** Marque blanche d'un locataire (F9.11, `GET /style`) : nom et logo à la place de ceux de graal. */
export type SidebarBrand = { name?: string | undefined; logoUrl?: string | undefined };

/**
 * L'en-tête de la barre latérale. Sans marque : le logo graal. Avec un logo : l'image (repli sur la
 * marque graal si elle ne charge pas) ; avec un nom : le nom, à côté du sigle ou du logo.
 */
function BrandHeader({ brand, collapsed }: { brand: SidebarBrand | undefined; collapsed: boolean }) {
  const { t } = useTranslation();
  const [failed, setFailed] = useState<string | undefined>(undefined);
  const logo = brand?.logoUrl && failed !== brand.logoUrl ? brand.logoUrl : undefined;
  const name = brand?.name;
  if (!logo && !name)
    return collapsed ? <Sigle className="h-4" /> : <Wordmark className="h-7 text-foreground" />;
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
  if (collapsed || !name) return logo ? mark : <Wordmark className="h-7 text-foreground" />;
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
  /** Entrée du bloc « Projet » ouvert : survol et état actif dans la teinte de l'accent (règle 22). */
  inProject?: boolean;
  activeItem: NavItemId | undefined;
  badges: Partial<Record<NavItemId, number>>;
  hrefFor: ((id: NavItemId) => string | undefined) | undefined;
  guard: ((item: NavItem, node: ReactNode) => ReactNode) | undefined;
};

/** Une entrée : lien routé si elle a une cible, sinon (design lab seulement) un bouton de maquette. */
function NavEntry({ item, inProject, activeItem, badges, hrefFor, guard }: EntryProps & { item: NavItem }) {
  const { t } = useTranslation();
  const label = t(`nav.items.${item.id}`);
  const badge = badges[item.id];
  const href = hrefFor?.(item.id);
  const active = item.id === activeItem;
  const entry = (
    <SidebarMenuItem
      // Bloc Projet : l'entrée active épaissit la barre d'accent du bloc (4 px de `signal-text` posés sur le
      // trait de 2 px, `PROJECT_TRACK`). Sur le <li> : le bouton est en `overflow-hidden`.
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
            ? // Projet ouvert : fond d'accent à 20 % (30 % en sombre) sur le bloc déjà teinté, graisse 600 ; le
              // texte reste `foreground` (`signal-text` passerait sous 4,5:1 sur ce fond en clair).
              isPlainDirection()
              ? // Console « plate » (Diametral) : survol et entrée active en gris, comme l'Agentic Platform ;
                // seule la barre de 4 px garde l'accent (le fond actif est posé par app.css).
                'pl-1.5 hover:bg-sidebar-accent data-active:font-semibold'
              : 'pl-1.5 hover:bg-signal/10 data-active:bg-signal/20 data-active:font-semibold dark:data-active:bg-signal/30'
            : // Organisation : liseré d'accent de 2 px à gauche (arbitrage DA-2), en `signal-text` — 4,5:1 au
              // moins sur la barre dans les deux modes (contrast.test).
              'data-active:before:absolute data-active:before:inset-y-1.5 data-active:before:left-0 data-active:before:w-0.5 data-active:before:rounded-full data-active:before:bg-signal-text',
        )}
        {...(href ? { asChild: true } : { disabled: hrefFor !== undefined })}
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
  return (item.permission || item.scope) && guard ? <>{guard(item, entry)}</> : entry;
}

function NavEntries({ group, ...props }: EntryProps & { group: NavGroup }) {
  return (
    <SidebarMenu className="gap-px">
      {group.items.map((item) => (
        <Fragment key={item.id}>
          <NavEntry item={item} {...props} />
        </Fragment>
      ))}
    </SidebarMenu>
  );
}

/**
 * Libellé de portée (« PROJET », « ORGANISATION ») : la grammaire des libellés de groupe (mono, capitales).
 * Sans la direction de la nuit (`<html data-direction="plain">`, thème Diametral), les libellés de groupe
 * perdent la mono : celui-ci aussi.
 */
const SCOPE_CAPTION =
  'block font-mono text-caption text-muted-foreground uppercase [[data-direction=plain]_&]:font-sans';

/**
 * Bloc « Projet » ouvert (retour de Vincent du 2026-11-05 : contraste trop faible en prod). Fond teinté de
 * l'accent à 10 % (`bg-signal/10` = `color-mix` de Tailwind sur `--color-signal`, aucune valeur écrite),
 * bordure `signal`, coins `rounded-xl`. Le contraste AA des textes posés dessus est mesuré par
 * `e2e/projet-contexte.spec.ts`, dans les deux modes. Replié : la bordure s'efface, la teinte reste.
 */
const PROJECT_OPEN_FRAME =
  'rounded-xl border border-signal bg-signal/10 px-0.5 py-1 dark:bg-signal/14 group-data-[collapsible=icon]:border-transparent group-data-[collapsible=icon]:p-0';
/**
 * Hors projet (et design lab) : le cadre neutre, rien n'y évoque un projet ouvert. C'est aussi le cadre du
 * projet ouvert dans une console « plate » (thème qui n'hérite pas de graal-night, Diametral) : fond et
 * bordure neutres, comme la barre latérale de l'Agentic Platform ; l'entrée active y porte seule l'accent.
 */
const PROJECT_CLOSED_FRAME =
  'rounded-xl border border-sidebar-border bg-surface-1 p-0.5 group-data-[collapsible=icon]:border-transparent group-data-[collapsible=icon]:bg-transparent group-data-[collapsible=icon]:p-0';
/**
 * Barre d'accent verticale de 2 px sur toute la hauteur des entrées du projet ouvert ; repliée, elle s'efface.
 * Retrait de 6 px (4 + 2), entrées collées au trait et rentrées de 6 px au lieu de 8 (`NavEntry`) : à 8 px de
 * plus, « Assistant documentaire » est tronqué (contrôlé par `e2e/projet-contexte.spec.ts`).
 */
const PROJECT_TRACK =
  'ml-1 border-l-2 border-signal group-data-[collapsible=icon]:ml-0 group-data-[collapsible=icon]:border-l-0';
/** Le même trait, neutre, dans une console « plate ». */
const PLAIN_PROJECT_TRACK =
  'ml-1 border-l-2 border-sidebar-border group-data-[collapsible=icon]:ml-0 group-data-[collapsible=icon]:border-l-0';

/**
 * Pastille de la couleur du projet (`badge`, palette de `lib/project-colors.ts`, tokens seulement). Décorative :
 * le nom du projet est toujours écrit à côté. Contraste ≥ 3:1 sur le bloc ouvert, mesuré par
 * `e2e/projet-vue-ensemble.spec.ts` dans les deux modes.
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

/** Les entrées montrées par l'aperçu : les trois premières du bloc « Projet », la première active. */
const PREVIEW_ENTRIES = 3;

/**
 * Aperçu du bloc « Projet » ouvert, pour le choix de la couleur d'un projet (réglages du projet). Mêmes
 * classes que la barre latérale, mais le mode est EXPLICITE (`mode`) et aucune variante `dark:` n'est
 * employée : l'aperçu clair est posé sous `data-mode="light"` (qui redéclare chaque token) au milieu
 * d'une page sombre, où une variante `dark:` s'appliquerait encore. Statique : ni lien, ni menu.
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
              {/* `data-slot` + `data-active` : les règles de `styles/app.css` (chasse fixe, aplat de l'entrée active)
                  s'appliquent comme dans la vraie barre latérale. */}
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
 * En-tête du bloc « Projet » : le projet ouvert (ou « Choisir un projet ») et son sélecteur. Replié, il
 * ne reste que l'icône, et l'infobulle nomme le projet. Choisir un projet change d'URL (la coquille garde
 * la section) ; « Tous les projets » sort du projet. Sans `project` (design lab) : en-tête statique.
 */
function ProjectHeader({ project, collapsed }: { project: ProjectSwitch | undefined; collapsed: boolean }) {
  const { t } = useTranslation();
  const current = project?.current;
  // Console « plate » : ni l'icône ni le libellé ne prennent l'accent.
  const accent = Boolean(current) && !isPlainDirection();
  const body = (
    <>
      <FolderKanbanIcon className={accent ? 'text-signal-text' : 'text-muted-foreground'} />
      {/* Replié : le libellé est masqué (sinon sa première lettre dépasse de l'icône), l'infobulle nomme le projet. */}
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
 * Barre latérale : 240 px dépliée, 52 px repliée (⌘B). Deux portées (retour de Vincent du 2026-11-04,
 * « on a du mal à voir qu'on est dans un projet ») :
 *   - en tête, le bloc **Projet**, encadré : le projet ouvert, son sélecteur, puis SES entrées (vue
 *     d'ensemble, jobs, workflows…). Sans projet ouvert, il le dit, propose d'en choisir un ou de
 *     reprendre le dernier ouvert, et ne liste pas les entrées du projet ;
 *   - dessous, l'**Organisation**, sous le nom du locataire : ses projets, ses données, ses réglages.
 * Les portées viennent de `nav.ts` (`NavGroup.scope`) ; `nav-targets.test.ts` vérifie qu'elles disent vrai.
 */
export function AppSidebar({
  activeItem,
  badges = {},
  hrefFor,
  brand,
  guard,
  tenant,
  project,
}: {
  brand?: SidebarBrand;
  activeItem?: NavItemId | undefined;
  badges?: Partial<Record<NavItemId, number>> | undefined;
  /**
   * Cible de chaque entrée. Les écrans arrivent un par un (J3) : une entrée sans cible reste un
   * bouton inerte plutôt qu'un lien mort. Le design lab n'en passe pas — son rendu est inchangé.
   */
  hrefFor?: (id: NavItemId) => string | undefined;
  /**
   * Lot L08 : garde d'une entrée qui porte `permission` (`Can mode="hide"` sur le locataire, posé par
   * `ConsoleShell`) ou `scope` (ADR 0089). Absente (design lab) : toutes les entrées s'affichent, rendu inchangé.
   */
  guard?: (item: NavItem, node: ReactNode) => ReactNode;
  /** L'organisation (le locataire de l'URL) : son nom coiffe les entrées du locataire. */
  tenant: Tenant;
  /** Projets du locataire et projet ouvert : alimentent le bloc « Projet ». */
  project?: ProjectSwitch | undefined;
}) {
  const { t } = useTranslation();
  const { state, toggleSidebar } = useSidebar();
  const collapsed = state === 'collapsed';
  // Thème de déploiement sans la direction de la nuit (Diametral) : bloc Projet neutre.
  const plain = isPlainDirection();
  const entry: EntryProps = { activeItem, badges, hrefFor, guard };
  const current = project?.current;

  // role="navigation" : le conteneur shadcn est un <div> ; sans lui, la barre latérale n'est pas
  // un point de repère de navigation pour un lecteur d'écran.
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
        {/* Bloc Projet : ouvert, teinté de l'accent et bordé `signal` (neutre en console « plate ») ; hors projet, cadre
            neutre. Replié, la bordure s'efface. */}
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
              // Hors projet, les entrées du projet ne sont PAS listées : elles rouvriraient en silence le
              // dernier projet (`ProjectResolver`). On le dit, et l'on propose de le reprendre ; la palette ⌘K
              // garde ces entrées (groupe « Projet »), pour qui les cherche par leur nom.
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

        {/* Organisation : le nom du locataire, puis ses groupes (libellés en capitales, comme avant). */}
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
                <NavEntries group={group} {...entry} />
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
              {/* Libellé court : « Réduire la barre latérale » sortait en « Réduire la barre laté… » (Geist Mono, 240 px). */}
              <span>{t('nav.collapseShort')}</span>
            </SidebarMenuButton>
          </SidebarMenuItem>
        </SidebarMenu>
      </SidebarFooter>
    </Sidebar>
  );
}
