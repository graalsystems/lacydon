// SPDX-License-Identifier: Apache-2.0
import { screen } from '@testing-library/react';
import type { AnchorHTMLAttributes, ReactNode } from 'react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import i18n from '@/i18n';
import { createTestQueryClient, renderWithProviders, seedPermissions, stubFetch } from '@/test/render';
import { listStreams } from './stream-api';
import { StreamsPage } from './stream-pages';

// No router in screen tests: a link renders its address.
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
  id: 'str_measures',
  name: 'substation-measurements',
  type: 'managed',
  options: { type: 'kafka' },
  status: 'running',
};

/** What `GET /streams` REALLY returns (`StreamHandler#findStreams`, `Page<Stream>`), not the array of the contract. */
const backendPage = (content: unknown[]) => ({
  content,
  number: 0,
  size: 20,
  total: content.length,
  pages: 1,
  first: true,
  last: true,
});

describe('streams — production regression of 2026-10-30', () => {
  it('listStreams accepts the backend page AND the contract array', async () => {
    stubFetch([{ match: /\/streams(\?|$)/u, body: backendPage([STREAM]) }]);
    expect((await listStreams()).items.map((stream) => stream.id)).toEqual(['str_measures']);
    stubFetch([{ match: /\/streams(\?|$)/u, body: [STREAM] }]);
    expect((await listStreams()).items.map((stream) => stream.id)).toEqual(['str_measures']);
  });

  it('listStreams reads ALL pages (page/size per the contract), not only the first 20 streams', async () => {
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

  it('the list renders on a backend page (before: error boundary)', async () => {
    stubFetch([{ match: /\/streams(\?|$)/u, body: backendPage([STREAM]) }]);
    const client = seedPermissions(createTestQueryClient(), {
      tenantId: 't1',
      resource: { type: 'tenant', id: 't1' },
      granted: ['/stream/create'],
    });
    renderWithProviders(<StreamsPage tenantId="t1" />, { client });
    expect(await screen.findByText('substation-measurements')).toBeTruthy();
  });

  it('an empty page (167 bytes in prod) gives the empty state, not an error', async () => {
    stubFetch([{ match: /\/streams(\?|$)/u, body: backendPage([]) }]);
    renderWithProviders(<StreamsPage tenantId="t1" />);
    expect(await screen.findByText(i18n.t('admin.streams.empty.title'))).toBeTruthy();
  });
});
