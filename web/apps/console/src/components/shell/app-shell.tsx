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
import type { ContributedNavEntry, NavItem, NavItemId } from './nav';
import { TopBar, type TopBarProps } from './top-bar';
import type { AgentConnection, AgentEvent } from './types';

export type AppShellProps = Omit<
  TopBarProps,
  'agentsOpen' | 'onToggleAgents' | 'onOpenPalette' | 'agentsOnline'
> & {
  activeItem?: NavItemId;
  navBadges?: Partial<Record<NavItemId, number>>;
  navHrefFor?: (id: NavItemId) => string | undefined;
  /** Tenant white labeling (F9.11); absent = the graal brand (design lab). */
  brand?: SidebarBrand;
  /** Entries of the add-on modules; the ⌘K palette takes its own through `paletteRouting`. */
  navContributed?: readonly ContributedNavEntry[];
  /** Guard of entries subject to a permission (lot L08); absent in the design lab. */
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
  /** Real targets of the ⌘K palette; absent in the design lab (mockup rendering). */
  paletteRouting?: PaletteRouting;
  children: ReactNode;
};

/**
 * Application shell: sidebar (⌘B), top bar, content area in an inset panel,
 * ⌘K palette and ⌘J Agents panel (overlay sheet: the page does not move when it opens).
 */
export function AppShell({
  activeItem,
  navBadges,
  navHrefFor,
  brand,
  navGuard,
  navContributed,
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
        contributed={navContributed}
        // The same tenant and the same projects as the breadcrumb: the "Project" block and the
        // "Organization" header of the sidebar (Vincent's feedback of 2026-11-04).
        tenant={topBar.tenant}
        project={topBar.project}
      />
      {/* Flat layout ("orchestration console" pass, 2026-09-30): the sidebar
          dark and bordered on the left, the content directly on the background, without inset panel or shadow. */}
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
        Agents panel as an OVERLAY (2026-10-30, Vincent's request): until then a 400 px column
        inserted to the right of the content, which narrowed the page when opened (tables recomputed, tabs
        wrapped). A Radix sheet: nothing moves underneath, focus trapped and returned to the button,
        Escape and a         click outside the panel close it. The dialog title is hidden: the panel
        already carries its own, visible.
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
