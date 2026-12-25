// SPDX-License-Identifier: Apache-2.0
import { createMemoryHistory, createRootRoute, createRouter, RouterProvider } from '@tanstack/react-router';
import { act, screen, waitFor } from '@testing-library/react';
import type { ReactNode } from 'react';
import { afterAll, beforeAll, beforeEach, describe, expect, it, vi } from 'vitest';
import { platformModulesQuery } from '@/api/queries';
import { PermissionsProvider } from '@/components/patterns';
import { AppSidebar } from '@/components/shell/app-sidebar';
import { CommandPalette } from '@/components/shell/command-palette';
import { SidebarProvider } from '@/components/ui/sidebar';
import type { ContractCatalogTable } from '@/features/data/catalog/catalog-api';
import i18n from '@/i18n';
import { createTestQueryClient, renderWithProviders, seedPermissions, stubFetch } from '@/test/render';
import { ModulePage } from './module-page';
import { checkModules, findPage, modules } from './registry';
import { useModuleNavEntries } from './use-module-nav';
import { useModuleTableTabs } from './use-module-table-tabs';

vi.mock('@/modules/installed', () => import('../../e2e/fixtures/console-module/installed'));
// The shell needs a session and a whole router: only its permissions matter here.
vi.mock('@/features/shell/console-shell', () => ({
  ConsoleShell: ({ tenantId, children }: { tenantId: string; children: ReactNode }) => (
    <PermissionsProvider tenantId={tenantId}>{children}</PermissionsProvider>
  ),
}));

const TENANT = 'energie-demo';
const RESOURCE = { type: 'tenant', id: TENANT };

beforeAll(() => {
  globalThis.ResizeObserver ??= class {
    observe() {}
    unobserve() {}
    disconnect() {}
  } as unknown as typeof ResizeObserver;
  Element.prototype.scrollIntoView ??= () => undefined;
  vi.stubGlobal('matchMedia', () => ({
    matches: false,
    addEventListener: () => undefined,
    removeEventListener: () => undefined,
  }));
});
beforeEach(() => act(async () => void (await i18n.changeLanguage('fr'))));
afterAll(() => vi.unstubAllGlobals());

/** What the server lists, and what the user may do on the tenant. */
function platform({ features = ['reports', 'table-facts'], granted = ['/tenant/admin'] } = {}) {
  const server = { extension_api: 1, modules: [{ id: 'sample', name: 's', version: '1', features }] };
  stubFetch([
    { match: /\/me$/, body: { id: 'usr_camille' } },
    { match: /\/permissions/, body: granted },
    { match: /\/modules$/, body: server },
  ]);
  const client = createTestQueryClient();
  // Seeded as well as served: the first render has it all, whatever the load of the machine.
  client.setQueryData(platformModulesQuery(TENANT).queryKey, server);
  return seedPermissions(client, { tenantId: TENANT, resource: RESOURCE, granted });
}

function Navigation({ palette }: { palette?: boolean }) {
  const entries = useModuleNavEntries(TENANT, 'sample/reports');
  if (palette)
    return (
      <CommandPalette
        open
        onOpenChange={() => undefined}
        recent={[]}
        onOpenAgents={() => undefined}
        modePreference="dark"
        onSelectMode={() => undefined}
        routing={{ hrefFor: () => undefined, onNavigate: () => undefined, contributed: entries }}
      />
    );
  return (
    <SidebarProvider>
      <AppSidebar tenant={{ id: TENANT, name: TENANT, realm: TENANT }} contributed={entries} />
    </SidebarProvider>
  );
}

/** The sidebar links need a router. Loaded before the cache is filled: a seed that nobody observes is dropped at once. */
async function renderNavigation(offered?: Parameters<typeof platform>[0], palette = false) {
  const router = createRouter({
    routeTree: createRootRoute({
      component: () => (
        <PermissionsProvider tenantId={TENANT}>
          <Navigation palette={palette} />
        </PermissionsProvider>
      ),
    }),
    history: createMemoryHistory(),
  });
  await router.load();
  return renderWithProviders(<RouterProvider router={router as never} />, { client: platform(offered) });
}

/** By text: working out the accessible name of every link of the sidebar takes seconds on a loaded machine. */
const link = (name: string) => screen.queryByText(name)?.closest('a') ?? null;

describe('navigation of the add-on modules', () => {
  it('lists the pages the server offers, after the entries of the core in their group', async () => {
    await renderNavigation();
    await waitFor(() => expect(link('Rapports témoins')).not.toBeNull());
    const reports = link('Rapports témoins')!;
    expect(reports.getAttribute('href')).toBe(`/${TENANT}/modules/sample/reports`);
    const group = reports.closest('[data-slot="sidebar-group"]')!;
    const labels = [...group.querySelectorAll('li')].map((item) => item.textContent);
    expect(labels).toContain(i18n.t('nav.items.catalog'));
    expect(labels.at(-1)).toBe('Rapports témoins');
    await waitFor(() => expect(link('Tampons')).not.toBeNull());
  });

  it('hides a page whose feature the server does not list', async () => {
    const { client } = await renderNavigation({ features: ['table-facts'] });
    await waitFor(() => expect(client.isFetching()).toBe(0));
    expect(link('Rapports témoins')).toBeNull();
    expect(link('Tampons')).toBeNull();
  });

  it('hides a page from who lacks its permission', async () => {
    await renderNavigation({ granted: [] });
    await waitFor(() => expect(link('Rapports témoins')).not.toBeNull());
    expect(link('Tampons')).toBeNull();
  });

  it('has the same entries in the ⌘K palette, in French and in English', async () => {
    await renderNavigation({ granted: [] }, true);
    expect((await screen.findByTestId('palette-module-sample/reports')).textContent).toBe('Rapports témoins');
    expect(screen.queryByTestId('palette-module-sample/stamps')).toBeNull();
    await act(async () => void (await i18n.changeLanguage('en')));
    expect(screen.getByTestId('palette-module-sample/reports').textContent).toBe('Sample reports');
  });
});

describe('page of an add-on module', () => {
  const open = (url: string, client = platform(), moduleId = 'sample') =>
    renderWithProviders(<ModulePage tenantId={TENANT} moduleId={moduleId} url={url} />, { client });

  it('loads the page and hands it what follows its path', async () => {
    open('reports/a/b');
    expect((await screen.findByTestId('sample-where')).textContent).toBe(`${TENANT}:a/b`);
  });

  it.each([
    ['sample', 'nothing'],
    ['sample', 'reportsx'],
    ['sample', ''],
    ['absent', 'reports'],
  ])('shows “not found” for %s/%s', (moduleId, url) => {
    open(url, platform(), moduleId);
    expect(screen.getByTestId('resource-state-not-found')).toBeTruthy();
  });

  it('says “unavailable” in front of a server without the feature', async () => {
    open('reports', platform({ features: [] }));
    expect(await screen.findByTestId('resource-state-unavailable')).toBeTruthy();
  });

  it('refuses who lacks the permission of the page', async () => {
    open('stamps', platform({ granted: [] }));
    expect(await screen.findByTestId('resource-state-forbidden')).toBeTruthy();
    expect(screen.queryByTestId('sample-page')).toBeNull();
  });

  it('says “unavailable” in front of a server without `GET /modules`', async () => {
    stubFetch([]);
    open('reports', createTestQueryClient());
    expect(await screen.findByTestId('resource-state-unavailable')).toBeTruthy();
  });

  it('gives a path to the longest page that leads it', () => {
    expect(findPage('sample', 'reports/42/')?.rest).toBe('42');
  });
});

describe('table tabs of the add-on modules', () => {
  const table = { id: 'tbl_1' } as ContractCatalogTable;
  const path = { level: 'table', layer: 'raw', database: 'db', table: 't' } as const;

  function Tabs() {
    const tabs = useModuleTableTabs(TENANT, path, table);
    return (
      <>
        {tabs.map((tab) => (
          <section key={tab.id} data-testid={tab.id}>
            {tab.label}
            {tab.content()}
          </section>
        ))}
      </>
    );
  }

  const inShell = (
    <PermissionsProvider tenantId={TENANT}>
      <Tabs />
    </PermissionsProvider>
  );

  it('adds the tab the server offers and hands it the table and its path', async () => {
    renderWithProviders(inShell, { client: platform({ granted: ['/catalog/read'] }) });
    expect((await screen.findByTestId('sample-tab')).textContent).toBe('raw.db.t tbl_1');
    expect(screen.getByTestId('module:sample:facts').textContent).toContain('Témoin');
  });

  it('adds a tab that needs a permission only for who holds it', async () => {
    const { client, unmount } = renderWithProviders(inShell, {
      client: platform({ granted: ['/catalog/read'] }),
    });
    await waitFor(() => expect(client.isFetching()).toBe(0));
    expect(screen.getByTestId('module:sample:facts')).toBeTruthy();
    expect(screen.queryByTestId('module:sample:reserved')).toBeNull();
    unmount();
    renderWithProviders(inShell, { client: platform({ granted: ['/tenant/*'] }) });
    expect((await screen.findByTestId('module:sample:reserved')).textContent).toContain('Réservé');
  });

  it('adds nothing without the feature', async () => {
    const { client } = renderWithProviders(<Tabs />, { client: platform({ features: ['reports'] }) });
    await waitFor(() => expect(client.isFetching()).toBe(0));
    expect(screen.queryByTestId('module:sample:facts')).toBeNull();
  });
});

describe('modules that cannot work', () => {
  const sample = modules[0]!;

  it('refuses an id already taken', () => {
    expect(() => checkModules([sample, sample])).toThrow('"sample" is already taken');
  });

  it('refuses two pages with the same path, and a label missing in a language', () => {
    const [page] = sample.pages;
    expect(() => checkModules([{ ...sample, pages: [page!, page!] }])).toThrow('already taken');
    expect(() => checkModules([{ ...sample, locales: { ...sample.locales, en: {} } }])).toThrow(
      'no "en" text',
    );
  });

  it('refuses to start: importing the registry fails', async () => {
    vi.resetModules();
    vi.doMock('@/modules/installed', () => ({ installedModules: [sample, sample] }));
    await expect(import('./registry')).rejects.toThrow('already taken');
  });
});
