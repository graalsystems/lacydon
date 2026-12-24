// SPDX-License-Identifier: Apache-2.0
import { LOGO_PARTS } from '@graalsystems/brand';
import type { ResolvedTheme } from '@graalsystems/theme';
import acmeRaw from '@graalsystems/themes/example/folder/theme.resolved.json?raw';
import { render, screen } from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { SidebarProvider } from '@/components/ui/sidebar';
import { TooltipProvider } from '@/components/ui/tooltip';
import { prefetchDeploymentTheme, resetDeploymentTheme } from '@/features/branding/deployment-theme';
import { resetRuntimeEnv } from '@/lib/env';
import { AppSidebar } from './app-sidebar';

const json = (body: unknown) =>
  new Response(JSON.stringify(body), { status: 200, headers: { 'Content-Type': 'application/json' } });
const css = (parent: string) =>
  new Response(
    `/* @graalsystems/theme 0.1.0 — theme "acme" (extends ${parent}) — generated, do not edit */\n`,
    {
      status: 200,
    },
  );

/** jsdom does not load stylesheets: the theme sheet "loads" as soon as it is added. */
function stylesheetsLoad() {
  const observer = new MutationObserver((records) => {
    for (const record of records)
      for (const node of Array.from(record.addedNodes))
        if (node instanceof HTMLLinkElement && node.rel === 'stylesheet')
          queueMicrotask(() => node.dispatchEvent(new Event('load')));
  });
  observer.observe(document.head, { childList: true });
  return () => observer.disconnect();
}

/** The example theme served on /theme, whose `theme.css` says it inherits from `parent`. */
async function deployTheme(parent: string) {
  vi.spyOn(globalThis, 'fetch').mockImplementation((input) =>
    Promise.resolve(
      String(input).endsWith('/theme.css') ? css(parent) : json(JSON.parse(acmeRaw) as ResolvedTheme),
    ),
  );
  await prefetchDeploymentTheme('/theme', 2500, () => Promise.resolve(undefined));
}

const PROJECT = { id: 'prj_conso', name: 'conso-energie', badge: 'red' };

function renderSidebar() {
  render(
    <TooltipProvider>
      <SidebarProvider>
        <AppSidebar
          activeItem="overview"
          tenant={{ id: 'energie-demo', name: 'energie-demo', realm: 'energie-demo' }}
          project={{
            current: PROJECT,
            projects: [PROJECT],
            onSelect: () => undefined,
            onShowAll: () => undefined,
          }}
        />
      </SidebarProvider>
    </TooltipProvider>,
  );
  return screen.getByTestId('sidebar-project');
}

describe('sidebar: header and open project block', () => {
  let stop = () => undefined as void;
  beforeEach(() => {
    // jsdom has no matchMedia (read by SidebarProvider for mobile mode): a wide screen.
    vi.stubGlobal(
      'matchMedia',
      (query: string) =>
        ({
          matches: false,
          media: query,
          addEventListener: () => undefined,
          removeEventListener: () => undefined,
        }) as unknown as MediaQueryList,
    );
    resetDeploymentTheme();
    window.__GRAAL_ENV__ = { apiUrl: '/api', themeUrl: '/theme' };
    resetRuntimeEnv();
    stop = stylesheetsLoad();
  });
  afterEach(() => {
    stop();
    resetDeploymentTheme();
    vi.restoreAllMocks();
    vi.unstubAllGlobals();
  });

  it('shows the whole graal logo in the header, "SYSTEMS" included', () => {
    renderSidebar();
    const header = document.querySelector('[data-sidebar="header"]');
    const drawn = Array.from(header?.querySelectorAll('svg path') ?? [], (path) => path.getAttribute('d'));
    expect(drawn).toEqual(LOGO_PARTS.map((part) => part.d));
  });

  it('without a deployment theme (graal-night): tinted with the accent and bordered with `signal`', () => {
    const frame = renderSidebar();
    expect(frame.dataset['projectFrame']).toBe('accent');
    expect(frame.className).toContain('border-signal');
    expect(screen.getByTestId('sidebar-project-caption').className).toContain('text-signal-text');
  });

  it('“flat” console (a theme inheriting from graal, Diametral): neutral background and border, label without accent', async () => {
    await deployTheme('graal');
    const frame = renderSidebar();
    expect(frame.dataset['projectFrame']).toBe('neutral');
    expect(frame.className).not.toContain('signal');
    expect(frame.className).toContain('border-sidebar-border');
    expect(screen.getByTestId('sidebar-project-entries').className).not.toContain('border-signal');
    expect(screen.getByTestId('sidebar-project-caption').className).not.toContain('text-signal-text');
  });

  it('a theme inheriting from graal-night keeps the tinted block', async () => {
    await deployTheme('graal-night');
    expect(renderSidebar().dataset['projectFrame']).toBe('accent');
  });
});
