// SPDX-License-Identifier: Apache-2.0
import type { ReactNode } from 'react';
import { useTranslation } from 'react-i18next';
import { Sheet, SheetContent, SheetTitle } from '@/components/ui/sheet';
import { SidebarInset, SidebarProvider } from '@/components/ui/sidebar';
import { useHotkey } from '@/lib/use-hotkey';
import { useTheme } from '@/theme/theme-provider';
import { AgentsPanel } from './agents-panel';
import { AppSidebar, type SidebarBrand } from './app-sidebar';
import { CommandPalette, type PaletteRecent, type PaletteRouting } from './command-palette';
import type { NavItem, NavItemId } from './nav';
import { TopBar, type TopBarProps } from './top-bar';
import type { AgentConnection, AgentEvent } from './types';

export type AppShellProps = Omit<
  TopBarProps,
  'agentsOpen' | 'onToggleAgents' | 'onOpenPalette' | 'agentsOnline'
> & {
  activeItem?: NavItemId;
  navBadges?: Partial<Record<NavItemId, number>>;
  navHrefFor?: (id: NavItemId) => string | undefined;
  /** Marque blanche du locataire (F9.11) ; absente = la marque graal (design lab). */
  brand?: SidebarBrand;
  /** Garde des entrées soumises à un droit (lot L08) ; absente dans le design lab. */
  navGuard?: (item: NavItem, node: ReactNode) => ReactNode;
  sidebarOpen: boolean;
  onSidebarOpenChange: (open: boolean) => void;
  paletteOpen: boolean;
  onPaletteOpenChange: (open: boolean) => void;
  agentsOpen: boolean;
  onAgentsOpenChange: (open: boolean) => void;
  agents: AgentConnection[];
  agentEvents: AgentEvent[];
  mcpUrl: string;
  mcpTenantId?: string;
  recent: PaletteRecent[];
  suggestedJob?: string;
  /** Cibles réelles de la palette ⌘K ; absent dans le design lab (rendu de maquette). */
  paletteRouting?: PaletteRouting;
  children: ReactNode;
};

/**
 * Coquille applicative : barre latérale (⌘B), barre supérieure, zone de contenu en panneau inséré,
 * palette ⌘K et panneau Agents ⌘J (feuille en surimpression : la page ne bouge pas à l'ouverture).
 */
export function AppShell({
  activeItem,
  navBadges,
  navHrefFor,
  brand,
  navGuard,
  sidebarOpen,
  onSidebarOpenChange,
  paletteOpen,
  onPaletteOpenChange,
  agentsOpen,
  onAgentsOpenChange,
  agents,
  agentEvents,
  mcpUrl,
  mcpTenantId,
  recent,
  suggestedJob,
  paletteRouting,
  children,
  ...topBar
}: AppShellProps) {
  const { t } = useTranslation();
  const { preference, setMode } = useTheme();
  useHotkey('k', () => onPaletteOpenChange(!paletteOpen));
  useHotkey('j', () => onAgentsOpenChange(!agentsOpen));
  const agentsOnline = agents.filter((agent) => agent.online).length;

  return (
    <SidebarProvider open={sidebarOpen} onOpenChange={onSidebarOpenChange} className="h-full">
      <AppSidebar
        activeItem={activeItem}
        badges={navBadges}
        {...(navHrefFor ? { hrefFor: navHrefFor } : {})}
        {...(brand ? { brand } : {})}
        {...(navGuard ? { guard: navGuard } : {})}
        // Le même locataire et les mêmes projets que le fil d'Ariane : le bloc « Projet » et l'en-tête
        // « Organisation » de la barre latérale (retour de Vincent du 2026-11-04).
        tenant={topBar.tenant}
        project={topBar.project}
      />
      {/* Mise en page à plat (passe « console d'orchestration », 2026-09-30) : la barre latérale
          sombre et bordée à gauche, le contenu directement sur le fond, sans panneau inséré ni ombre. */}
      <SidebarInset className="h-full min-w-0 overflow-hidden bg-background">
        <div className="flex h-full min-h-0 flex-col overflow-hidden">
          <TopBar
            {...topBar}
            agentsOnline={agentsOnline}
            agentsOpen={agentsOpen}
            onToggleAgents={() => onAgentsOpenChange(!agentsOpen)}
            onOpenPalette={() => onPaletteOpenChange(true)}
          />
          <main className="min-h-0 min-w-0 flex-1 overflow-auto">{children}</main>
        </div>
      </SidebarInset>
      {/*
        Panneau Agents en SURIMPRESSION (2026-10-30, demande de Vincent) : jusque-là une colonne de 400 px
        insérée à droite du contenu, qui rétrécissait la page à l'ouverture (tableaux recalculés, onglets
        repliés). Une feuille Radix : rien ne bouge dessous, focus piégé et rendu au bouton, Échap et clic
        hors du panneau ferment. Le titre de dialogue est masqué : le panneau porte déjà le sien, visible.
      */}
      <Sheet open={agentsOpen} onOpenChange={onAgentsOpenChange}>
        <SheetContent
          side="right"
          showCloseButton={false}
          aria-describedby={undefined}
          className="gap-0 bg-surface-1 p-0 data-[side=right]:w-[400px] data-[side=right]:max-w-full data-[side=right]:sm:max-w-[400px]"
          data-testid="agents-sheet"
        >
          <SheetTitle className="sr-only">{t('agents.title')}</SheetTitle>
          <AgentsPanel
            agents={agents}
            events={agentEvents}
            now={topBar.now}
            mcpUrl={mcpUrl}
            {...(mcpTenantId ? { mcpTenantId } : {})}
            onClose={() => onAgentsOpenChange(false)}
          />
        </SheetContent>
      </Sheet>
      <CommandPalette
        open={paletteOpen}
        onOpenChange={onPaletteOpenChange}
        recent={recent}
        suggestedJob={suggestedJob}
        onOpenAgents={() => onAgentsOpenChange(true)}
        modePreference={preference}
        onSelectMode={setMode}
        {...(paletteRouting ? { routing: paletteRouting } : {})}
      />
    </SidebarProvider>
  );
}
