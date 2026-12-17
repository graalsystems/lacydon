// SPDX-License-Identifier: Apache-2.0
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

/** jsdom ne charge pas les feuilles de style : la feuille du thème « charge » aussitôt ajoutée. */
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

/** Le thème d'exemple servi sur /theme, dont `theme.css` dit hériter de `parent`. */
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

describe('barre latérale : bloc du projet ouvert', () => {
  let stop = () => undefined as void;
  beforeEach(() => {
    // jsdom n'a pas matchMedia (lu par SidebarProvider pour le mode mobile) : un écran large.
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

  it('sans thème de déploiement (graal-night) : teinté de l’accent et bordé `signal`', () => {
    const frame = renderSidebar();
    expect(frame.dataset['projectFrame']).toBe('accent');
    expect(frame.className).toContain('border-signal');
    expect(screen.getByTestId('sidebar-project-caption').className).toContain('text-signal-text');
  });

  it('console « plate » (thème qui hérite de graal, Diametral) : fond et bordure neutres, libellé sans accent', async () => {
    await deployTheme('graal');
    const frame = renderSidebar();
    expect(frame.dataset['projectFrame']).toBe('neutral');
    expect(frame.className).not.toContain('signal');
    expect(frame.className).toContain('border-sidebar-border');
    expect(screen.getByTestId('sidebar-project-entries').className).not.toContain('border-signal');
    expect(screen.getByTestId('sidebar-project-caption').className).not.toContain('text-signal-text');
  });

  it('un thème qui hérite de graal-night garde le bloc teinté', async () => {
    await deployTheme('graal-night');
    expect(renderSidebar().dataset['projectFrame']).toBe('accent');
  });
});
