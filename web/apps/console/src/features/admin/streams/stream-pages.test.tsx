// SPDX-License-Identifier: Apache-2.0
import { screen } from '@testing-library/react';
import type { AnchorHTMLAttributes, ReactNode } from 'react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import i18n from '@/i18n';
import { createTestQueryClient, renderWithProviders, seedPermissions, stubFetch } from '@/test/render';
import { listStreams } from './stream-api';
import { StreamsPage } from './stream-pages';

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
  useNavigate: () => vi.fn(),
}));

afterEach(() => vi.unstubAllGlobals());

const STREAM = {
  id: 'str_mesures',
  name: 'mesures-postes-sources',
  type: 'managed',
  options: { type: 'kafka' },
  status: 'running',
};

/** Ce que rend VRAIMENT `GET /streams` (`StreamHandler#findStreams`, `Page<Stream>`), pas le tableau du contrat. */
const backendPage = (content: unknown[]) => ({
  content,
  number: 0,
  size: 20,
  total: content.length,
  pages: 1,
  first: true,
  last: true,
});

describe('streams — régression prod du 2026-10-30', () => {
  it('listStreams accepte la page du backend ET le tableau du contrat', async () => {
    stubFetch([{ match: /\/streams(\?|$)/u, body: backendPage([STREAM]) }]);
    expect((await listStreams()).items.map((stream) => stream.id)).toEqual(['str_mesures']);
    stubFetch([{ match: /\/streams(\?|$)/u, body: [STREAM] }]);
    expect((await listStreams()).items.map((stream) => stream.id)).toEqual(['str_mesures']);
  });

  it('listStreams lit TOUTES les pages (page/size au contrat), pas seulement les 20 premiers flux', async () => {
    const streams = Array.from({ length: 130 }, (_, i) => ({ ...STREAM, id: `str_${i}`, name: `flux-${i}` }));
    const pageOf = (page: number) => ({
      content: streams.slice(page * 100, page * 100 + 100),
      number: page,
      size: 100,
      total: streams.length,
      pages: 2,
      first: page === 0,
      last: page === 1,
    });
    stubFetch([
      { match: /\/streams\?page=0&size=100$/u, body: pageOf(0) },
      { match: /\/streams\?page=1&size=100$/u, body: pageOf(1) },
    ]);
    const all = await listStreams();
    expect(all.items).toHaveLength(130);
    expect(all.items.at(-1)?.id).toBe('str_129');
  });

  it('la liste se rend sur une page du backend (avant : frontière d’erreur)', async () => {
    stubFetch([{ match: /\/streams(\?|$)/u, body: backendPage([STREAM]) }]);
    const client = seedPermissions(createTestQueryClient(), {
      tenantId: 't1',
      resource: { type: 'tenant', id: 't1' },
      granted: ['/stream/create'],
    });
    renderWithProviders(<StreamsPage tenantId="t1" />, { client });
    expect(await screen.findByText('mesures-postes-sources')).toBeTruthy();
  });

  it('une page vide (167 octets en prod) donne l’état vide, pas une erreur', async () => {
    stubFetch([{ match: /\/streams(\?|$)/u, body: backendPage([]) }]);
    renderWithProviders(<StreamsPage tenantId="t1" />);
    expect(await screen.findByText(i18n.t('admin.streams.empty.title'))).toBeTruthy();
  });
});
