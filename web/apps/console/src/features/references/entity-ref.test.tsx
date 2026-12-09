// SPDX-License-Identifier: Apache-2.0
import { screen, waitFor } from '@testing-library/react';
import type { AnchorHTMLAttributes, ReactNode } from 'react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { renderWithProviders, stubFetch, type FetchRoute } from '@/test/render';
import { EntityName, EntityRef } from './entity-ref';
import { isOpaqueId, itemsOf, shortId } from './reference-kinds';

// Pas de routeur dans les tests d'écran : un lien rend son adresse.
vi.mock('@tanstack/react-router', () => ({
  Link: ({
    to,
    children,
    ...rest
  }: AnchorHTMLAttributes<HTMLAnchorElement> & { to: string; children?: ReactNode }) => (
    <a {...rest} href={to}>
      {children}
    </a>
  ),
}));

afterEach(() => vi.unstubAllGlobals());

const TENANT = 'energie-demo';
const UUID = 'a9607088-d68f-4f78-b2ae-521453a0a8bd';
const IDENTITIES = [
  { id: 'idn_agent_mcp', name: 'agent-mcp' },
  { id: 'idn_runner', name: 'conso-runner' },
];

const calls = (pattern: RegExp) =>
  vi.mocked(fetch).mock.calls.filter(([input]) => pattern.test(String(input))).length;

function stub(routes: FetchRoute[]) {
  stubFetch(routes);
}

describe('EntityRef', () => {
  it('montre le NOM et un lien vers la page de la référence', async () => {
    stub([{ match: /\/identities$/u, body: IDENTITIES }]);
    renderWithProviders(<EntityRef tenantId={TENANT} kind="identity" id="idn_agent_mcp" />);
    const link = await screen.findByRole('link', { name: 'agent-mcp' });
    expect(link.getAttribute('href')).toBe(`/${TENANT}/tokens/agents/idn_agent_mcp`);
    expect(link.getAttribute('data-reference')).toBe('identity');
  });

  it('un tableau de N lignes ne lance qu’UNE requête (la liste), pas N', async () => {
    stub([{ match: /\/identities$/u, body: IDENTITIES }]);
    renderWithProviders(
      <ul>
        {['idn_agent_mcp', 'idn_runner', 'idn_agent_mcp', 'idn_runner'].map((id, index) => (
          <li key={index}>
            <EntityRef tenantId={TENANT} kind="identity" id={id} />
          </li>
        ))}
      </ul>,
    );
    expect(await screen.findAllByRole('link', { name: 'conso-runner' })).toHaveLength(2);
    expect(calls(/\/identities/u)).toBe(1);
  });

  it('absente d’une liste complète : repli lisible, sans requête de détail (qui finirait en 404)', async () => {
    stub([{ match: /\/identities$/u, body: IDENTITIES }]);
    renderWithProviders(<EntityRef tenantId={TENANT} kind="identity" id={UUID} />);
    const fallback = await screen.findByRole('button', { name: new RegExp(UUID, 'u') });
    await waitFor(() => expect(fallback.hasAttribute('aria-busy')).toBe(false));
    expect(fallback.textContent).toContain('a9607088');
    expect(fallback.textContent).not.toContain(UUID);
    expect(screen.queryByRole('link')).toBeNull();
    expect(calls(new RegExp(`/identities/${UUID}`, 'u'))).toBe(0);
  });

  it('une liste refusée (403) n’est pas une erreur : l’identifiant court reste affiché', async () => {
    stub([{ match: /\/users$/u, status: 403, body: { code: 'FORBIDDEN', message: 'refusé' } }]);
    renderWithProviders(<EntityRef tenantId={TENANT} kind="user" id={UUID} />);
    const fallback = await screen.findByRole('button', { name: new RegExp(UUID, 'u') });
    await waitFor(() => expect(fallback.hasAttribute('aria-busy')).toBe(false));
    expect(fallback.textContent).toContain('a9607088');
  });

  it('une liste PAGINÉE qui ne la contient pas passe la main au détail', async () => {
    stub([
      {
        match: /\/workspaces\?/u,
        body: { content: [{ id: 'wks_autre', name: 'autre' }], number: 0, size: 1, total: 2, pages: 2 },
      },
      { match: /\/workspaces\/wks_notebook$/u, body: { id: 'wks_notebook', name: 'notebook-previsions' } },
    ]);
    renderWithProviders(<EntityRef tenantId={TENANT} kind="workspace" id="wks_notebook" />);
    const link = await screen.findByRole('link', { name: 'notebook-previsions' });
    expect(link.getAttribute('href')).toBe(`/${TENANT}/workspaces/wks_notebook`);
  });

  it('un « principal » est cherché parmi les utilisateurs, puis parmi les identités', async () => {
    stub([
      { match: /\/users$/u, body: [{ id: 'usr_yanis', firstname: 'Yanis', lastname: 'Benali' }] },
      { match: /\/identities$/u, body: IDENTITIES },
    ]);
    renderWithProviders(
      <>
        <EntityRef tenantId={TENANT} kind="principal" id="usr_yanis" />
        <EntityRef tenantId={TENANT} kind="principal" id="idn_agent_mcp" />
      </>,
    );
    expect((await screen.findByRole('link', { name: 'Yanis Benali' })).getAttribute('href')).toBe(
      `/${TENANT}/members/usr_yanis`,
    );
    expect((await screen.findByRole('link', { name: 'agent-mcp' })).getAttribute('href')).toBe(
      `/${TENANT}/tokens/agents/idn_agent_mcp`,
    );
  });

  it('un identifiant lisible non résolu reste entier (valeur héritée, nom en clair)', async () => {
    stub([
      { match: /\/users$/u, body: [] },
      { match: /\/identities$/u, body: [] },
    ]);
    renderWithProviders(<EntityRef tenantId={TENANT} kind="principal" id="Camille Martin" />);
    await waitFor(() => expect(screen.getByText('Camille Martin').hasAttribute('aria-busy')).toBe(false));
    expect(screen.queryByRole('button')).toBeNull();
  });

  it('sans identifiant : un tiret, aucune requête', () => {
    stub([]);
    renderWithProviders(<EntityRef tenantId={TENANT} kind="identity" id={undefined} />);
    expect(screen.getByText('—')).toBeTruthy();
    expect(vi.mocked(fetch)).not.toHaveBeenCalled();
  });
});

describe('EntityName', () => {
  it('lit le DÉTAIL (celui que la page charge déjà), en texte seul', async () => {
    stub([{ match: /\/projects\/prj_conso$/u, body: { id: 'prj_conso', name: 'client360' } }]);
    renderWithProviders(<EntityName tenantId={TENANT} kind="project" id="prj_conso" />);
    expect(await screen.findByText('client360')).toBeTruthy();
    expect(screen.queryByRole('link')).toBeNull();
    expect(calls(/\/projects$/u)).toBe(0);
  });
});

describe('identifiants', () => {
  it('un identifiant opaque se raccourcit, un identifiant lisible non', () => {
    expect(isOpaqueId(UUID)).toBe(true);
    expect(shortId(UUID)).toBe('a9607088');
    expect(shortId('idn_agent_mcp')).toBe('idn_agent_mcp');
    expect(shortId('energie-demo')).toBe('energie-demo');
  });

  it('une liste est complète si elle tient sur une page', () => {
    expect(itemsOf([{ id: 'a' }])).toEqual({ items: [{ id: 'a' }], complete: true });
    expect(itemsOf({ items: [{ id: 'a' }], total: 1, page: 0, size: 20, pages: 1 }).complete).toBe(true);
    expect(itemsOf({ content: [{ id: 'a' }], number: 0, size: 1, total: 3, pages: 3 }).complete).toBe(false);
  });
});
