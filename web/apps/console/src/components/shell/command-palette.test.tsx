// SPDX-License-Identifier: Apache-2.0
import { fireEvent, screen } from '@testing-library/react';
import { beforeAll, describe, expect, it, vi } from 'vitest';
import { renderWithProviders } from '@/test/render';
import { CommandPalette } from './command-palette';
import type { NavItemId } from './nav';

beforeAll(() => {
  // cmdk et Radix demandent ces API, absentes de jsdom.
  globalThis.ResizeObserver ??= class {
    observe() {}
    unobserve() {}
    disconnect() {}
  } as unknown as typeof ResizeObserver;
  Element.prototype.scrollIntoView ??= () => undefined;
});

const ROUTED: Partial<Record<NavItemId, string>> = {
  overview: '/t/projects/p',
  jobs: '/t/projects/p/jobs',
  workflows: '/t/projects/p/workflows',
  roles: '/t/roles',
};

function renderPalette(onNavigate = vi.fn(), withNewJob = false, onSelectMode = vi.fn()) {
  renderWithProviders(
    <CommandPalette
      open
      onOpenChange={() => undefined}
      recent={[{ id: 'r', label: 'inerte', hint: 'maquette' }]}
      onOpenAgents={() => undefined}
      modePreference="dark"
      onSelectMode={onSelectMode}
      routing={{
        hrefFor: (id) => ROUTED[id],
        onNavigate,
        newProjectHref: '/t/projects/new',
        ...(withNewJob ? { newJobHref: '/t/projects/p/jobs/new' } : {}),
        editorHref: '/t/editor',
        projects: [{ id: 'p2', name: 'meteo-references', href: '/t/projects/p2' }],
      }}
    />,
  );
  return onNavigate;
}

describe('palette ⌘K branchée sur les routes', () => {
  it('n’affiche que les entrées de navigation routées, et aucun récent inerte', () => {
    renderPalette();
    const ids = screen.getAllByTestId(/^palette-nav-/u).map((node) => node.getAttribute('data-testid'));
    expect(ids).toEqual([
      'palette-nav-overview',
      'palette-nav-jobs',
      'palette-nav-workflows',
      'palette-nav-roles',
    ]);
    expect(screen.queryByText('inerte')).toBeNull();
    expect(screen.queryByText('Create a job')).toBeNull();
  });

  it('chaque entrée mène à sa route', () => {
    const onNavigate = renderPalette();
    fireEvent.click(screen.getByTestId('palette-nav-workflows'));
    fireEvent.click(screen.getByTestId('palette-new-project'));
    fireEvent.click(screen.getByText('meteo-references'));
    expect(onNavigate.mock.calls.map(([href]) => href)).toEqual([
      '/t/projects/p/workflows',
      '/t/projects/new',
      '/t/projects/p2',
    ]);
  });

  it('« Créer un job » n’apparaît que dans un projet, et mène à l’assistant', () => {
    const onNavigate = renderPalette(vi.fn(), true);
    fireEvent.click(screen.getByTestId('palette-new-job'));
    expect(onNavigate).toHaveBeenCalledWith('/t/projects/p/jobs/new');
  });

  it('Apparence : clair, sombre, système — plus aucune direction visuelle', () => {
    const onSelectMode = vi.fn();
    renderPalette(vi.fn(), false, onSelectMode);
    const ids = screen.getAllByTestId(/^palette-mode-/u).map((node) => node.getAttribute('data-testid'));
    expect(ids).toEqual(['palette-mode-dark', 'palette-mode-light', 'palette-mode-system']);
    expect(screen.queryByText(/Graphite|Ultraviolet|Or ·/u)).toBeNull();
    fireEvent.click(screen.getByTestId('palette-mode-system'));
    expect(onSelectMode).toHaveBeenCalledWith('system');
  });
});
