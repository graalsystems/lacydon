// SPDX-License-Identifier: Apache-2.0
import { fireEvent, screen, waitFor } from '@testing-library/react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import type { ContractProject } from '@/api/contract';
import { PermissionsProvider } from '@/components/patterns';
import { PROJECT_COLORS } from '@/lib/project-colors';
import { createTestQueryClient, renderWithProviders, seedPermissions, stubFetch } from '@/test/render';
import { ThemeProvider } from '@/theme/theme-provider';
import { ProjectColorSection } from './project-color';

const TENANT = 'energie-demo';
/** Une couleur de l'ANCIENNE console (donnée stockée dans `badge`), pas une couleur d'interface. */
const legacyColor = (digits: string) => `#${digits}`;
const PROJECT: ContractProject = { id: 'prj_conso', name: 'conso-energie', badge: 'primary' };

const render = (project: ContractProject = PROJECT, granted = ['/project/edit']) =>
  renderWithProviders(
    <ThemeProvider>
      <PermissionsProvider tenantId={TENANT}>
        <ProjectColorSection tenantId={TENANT} project={project} />
      </PermissionsProvider>
    </ThemeProvider>,
    {
      client: seedPermissions(createTestQueryClient(), {
        tenantId: TENANT,
        resource: { type: 'project', id: 'prj_conso' },
        granted,
      }),
    },
  );

const saveButton = () => screen.getByTestId('project-color-save') as HTMLButtonElement;
const patchCalls = () =>
  (fetch as unknown as { mock: { calls: [RequestInfo, RequestInit][] } }).mock.calls.filter(
    ([, init]) => init?.method === 'PATCH',
  );

describe('couleur du projet', () => {
  afterEach(() => {
    vi.unstubAllGlobals();
  });

  it('une pastille par couleur de la palette, la couleur en place cochée, rien à enregistrer', () => {
    stubFetch([]);
    render();
    for (const color of PROJECT_COLORS)
      expect(screen.getByTestId(`project-color-${color.value}`)).toBeTruthy();
    expect(screen.getByTestId('project-color-primary').getAttribute('data-state')).toBe('on');
    expect(saveButton().disabled).toBe(true);
    // L'aperçu clair est toujours là ; la pastille de l'aperçu suit la couleur choisie.
    expect(screen.getByTestId('project-color-preview-light-dot').getAttribute('data-project-color')).toBe(
      'primary',
    );
  });

  it('choisir une couleur met l’aperçu à jour et n’envoie que `replace /badge`', async () => {
    stubFetch([{ match: /\/projects\/prj_conso$/u, body: { ...PROJECT, badge: 'teal' } }]);
    render();
    fireEvent.click(screen.getByTestId('project-color-teal'));
    expect(screen.getByTestId('project-color-preview-light-dot').getAttribute('data-project-color')).toBe(
      'teal',
    );
    expect(saveButton().disabled).toBe(false);
    fireEvent.click(saveButton());
    await waitFor(() => expect(patchCalls()).toHaveLength(1));
    const [url, init] = patchCalls()[0]!;
    expect(String(url)).toMatch(/\/projects\/prj_conso$/u);
    expect(JSON.parse(String(init.body))).toEqual([{ op: 'replace', path: '/badge', value: 'teal' }]);
  });

  it('un projet sans couleur reçoit `add /badge`', async () => {
    stubFetch([{ match: /\/projects\/prj_conso$/u, body: { ...PROJECT, badge: 'lime' } }]);
    const { badge: _omitted, ...bare } = PROJECT;
    render(bare);
    fireEvent.click(screen.getByTestId('project-color-lime'));
    fireEvent.click(saveButton());
    await waitFor(() => expect(patchCalls()).toHaveLength(1));
    expect(JSON.parse(String(patchCalls()[0]![1].body))).toEqual([
      { op: 'add', path: '/badge', value: 'lime' },
    ]);
  });

  it('un repère hérité (#hex) est signalé, aucune pastille cochée, rien n’est réécrit sans choix', () => {
    stubFetch([]);
    render({ ...PROJECT, badge: legacyColor('1a2b3c') });
    expect(screen.getByTestId('project-color-legacy').textContent).toContain(legacyColor('1a2b3c'));
    for (const color of PROJECT_COLORS)
      expect(screen.getByTestId(`project-color-${color.value}`).getAttribute('data-state')).toBe('off');
    expect(saveButton().disabled).toBe(true);
    expect(screen.getByTestId('project-color-preview-light-dot').getAttribute('data-project-color')).toBe(
      'neutral',
    );
  });

  it('sans /project/edit, « Enregistrer » reste grisé même après un choix', () => {
    stubFetch([]);
    render(PROJECT, []);
    fireEvent.click(screen.getByTestId('project-color-teal'));
    expect(saveButton().disabled).toBe(true);
  });
});
