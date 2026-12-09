// SPDX-License-Identifier: Apache-2.0
import { fireEvent, screen, waitFor } from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { PermissionsProvider } from '@/components/patterns';
import { resetRuntimeEnv } from '@/lib/env';
import { createTestQueryClient, renderWithProviders, seedPermissions } from '@/test/render';
import { styleKeys } from './style-api';
import { WhiteLabelPage } from './white-label-page';

const TENANT = 'energie-demo';
const OWN = `/api/v1/brand/${TENANT}/logo?v=0123456789abcdef`;
const vnd = { 'Content-Type': 'application/vnd.graal.systems.v1.style+json' };

function page(granted = ['/tenant/admin'], metadata: Record<string, unknown> = {}) {
  const client = seedPermissions(createTestQueryClient(), {
    tenantId: TENANT,
    resource: { type: 'tenant', id: TENANT },
    granted,
  });
  client.setQueryData(styleKeys.style(TENANT), { updated: 'v1', metadata });
  return renderWithProviders(
    <PermissionsProvider tenantId={TENANT}>
      <WhiteLabelPage tenantId={TENANT} />
    </PermissionsProvider>,
    { client },
  );
}

const pick = (file: File) =>
  fireEvent.change(screen.getByTestId('white-label-logo-input'), { target: { files: [file] } });

describe('marque blanche — téléverser le logo', () => {
  let fetchMock: ReturnType<typeof vi.fn>;
  const writes = (method: string) =>
    fetchMock.mock.calls.filter(([, init]) => (init as RequestInit | undefined)?.method === method);
  beforeEach(() => {
    window.__GRAAL_ENV__ = { apiUrl: '/api/v1' };
    resetRuntimeEnv();
    // Les relectures d'un cache amorcé (droits, `/me`) rendent la même chose : seul le style change.
    fetchMock = vi.fn(async (url: RequestInfo | URL, init?: RequestInit) => {
      const target = String(url);
      const json = { 'Content-Type': 'application/json' };
      if (/\/permissions/u.test(target)) return new Response('["/tenant/admin"]', { headers: json });
      if (/\/me\b/u.test(target)) return new Response('{"id":"usr_camille"}', { headers: json });
      return init?.method === 'PUT'
        ? new Response(JSON.stringify({ updated: 'v2', metadata: { logo_url: OWN } }), { headers: vnd })
        : new Response(JSON.stringify({ updated: 'v2', metadata: {} }), { headers: vnd });
    });
    vi.stubGlobal('fetch', fetchMock);
  });
  afterEach(() => vi.unstubAllGlobals());

  it('refuse avant le réseau un type autre que PNG/SVG et un fichier de plus de 256 Ko', () => {
    page();
    pick(new File(['GIF89a'], 'logo.gif', { type: 'image/gif' }));
    expect(screen.getByTestId('white-label-logo-problem').textContent).toContain('PNG or an SVG');
    pick(new File([new Uint8Array(256 * 1024 + 1)], 'logo.png', { type: 'image/png' }));
    expect(screen.getByTestId('white-label-logo-problem').textContent).toContain('256 KB');
    expect(
      fetchMock.mock.calls.filter(([, init]) => (init as RequestInit | undefined)?.method === 'PUT'),
    ).toEqual([]);
  });

  it('envoie l’image telle quelle, avec son type, sur PUT /style/logo', async () => {
    page();
    const file = new File([new Uint8Array([0x89, 0x50, 0x4e, 0x47])], 'logo.png', { type: 'image/png' });
    pick(file);
    await waitFor(() => expect(writes('PUT')).toHaveLength(1));
    const [url, init] = writes('PUT')[0] as [string, RequestInit];
    expect(url).toBe('/api/v1/style/logo');
    expect(new Headers(init.headers).get('Content-Type')).toBe('image/png');
    expect(init.body).toBe(file);
  });

  it('le bouton « Retirer » n’existe que pour un logo téléversé, et appelle DELETE', async () => {
    const { unmount } = page(['/tenant/admin'], { logo_url: 'https://cdn.test/l.png' });
    expect(screen.queryByTestId('white-label-logo-remove')).toBeNull();
    unmount();
    page(['/tenant/admin'], { logo_url: OWN });
    const remove = screen.getByTestId('white-label-logo-remove');
    await waitFor(() => expect((remove as HTMLButtonElement).disabled).toBe(false));
    fireEvent.click(remove);
    await waitFor(() => expect(writes('DELETE')).toHaveLength(1));
    expect((writes('DELETE')[0] as [string])[0]).toBe('/api/v1/style/logo');
  });
});
