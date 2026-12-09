// SPDX-License-Identifier: Apache-2.0
import { fireEvent, screen, waitFor } from '@testing-library/react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { PermissionsProvider } from '@/components/patterns';
import { resetRuntimeEnv } from '@/lib/env';
import { createTestQueryClient, renderWithProviders, seedPermissions, stubFetch } from '@/test/render';
import { ConnectionTestTab } from './connection-test';

const KEY = 'SHA256:q3Vb8m0Z5xR1yTqk2pLw7nE4sA9cD6fH0jK3uV5iO2g';
const SFTP = { id: 'cnx_sftp', name: 'sftp-meteo', type: 'sftp', host: 'sftp.exemple.fr', port: 22 };

/**
 * Les droits sur le projet sont mis en cache AVANT le rendu : `Can` rend son verdict au premier
 * rendu. Avant, un `waitFor` attendait la chaîne `/me` → `/permissions` → `Can` contre une échéance
 * d'horloge de 1 s, et le refus se constatait après une attente arbitraire de 50 ms.
 */
const render = (connection: Record<string, unknown> = SFTP, granted = ['/project/edit']) =>
  renderWithProviders(
    <PermissionsProvider tenantId="energie-demo">
      <ConnectionTestTab tenantId="energie-demo" projectId="prj_conso" connection={connection} />
    </PermissionsProvider>,
    {
      client: seedPermissions(createTestQueryClient(), {
        tenantId: 'energie-demo',
        resource: { type: 'project', id: 'prj_conso' },
        granted,
      }),
    },
  );

const runButton = () => screen.getByTestId('connection-test-run') as HTMLButtonElement;

describe('connexion — onglet Tester (POST …/test)', () => {
  afterEach(() => {
    resetRuntimeEnv();
    vi.unstubAllGlobals();
  });

  it('SFTP sans empreinte : l’empreinte observée s’affiche, « Épingler » envoie PATCH add /host_key', async () => {
    stubFetch([
      { match: /\/me$/u, body: { id: 'usr_camille' } },
      { match: /\/permissions/u, body: ['/project/edit'] },
      {
        match: /\/test$/u,
        body: { ok: false, latency_ms: 57, message: 'host key not pinned', host_key: KEY },
      },
      { match: /\/connections\/cnx_sftp$/u, body: { ...SFTP, host_key: KEY } },
    ]);
    render();
    expect(runButton().disabled).toBe(false);
    fireEvent.click(runButton());
    expect(await screen.findByTestId('connection-host-key-observed')).toBeTruthy();
    expect(screen.getByText(KEY)).toBeTruthy();
    expect(screen.getByTestId('connection-test-result').querySelector('[data-status="failed"]')).toBeTruthy();

    // Même droit, déjà en cache : « Épingler » est armé dès qu'il paraît.
    expect((screen.getByTestId('connection-host-key-pin') as HTMLButtonElement).disabled).toBe(false);
    fireEvent.click(screen.getByTestId('connection-host-key-pin'));
    await waitFor(() => {
      const calls = (fetch as unknown as { mock: { calls: [RequestInfo, RequestInit][] } }).mock.calls;
      const patch = calls.find(([, init]) => init?.method === 'PATCH');
      expect(patch).toBeDefined();
      expect(String(patch![0])).toMatch(/\/projects\/prj_conso\/connections\/cnx_sftp$/u);
      expect(new Headers(patch![1].headers).get('Content-Type')).toBe('application/json-patch+json');
      expect(JSON.parse(String(patch![1].body))).toEqual([{ op: 'add', path: '/host_key', value: KEY }]);
    });
  });

  it('une empreinte qui diffère de celle épinglée n’est JAMAIS épinglée d’ici', async () => {
    stubFetch([
      { match: /\/me$/u, body: { id: 'usr_camille' } },
      { match: /\/permissions/u, body: ['/project/edit'] },
      { match: /\/test$/u, body: { ok: false, message: 'host key mismatch', host_key: KEY } },
    ]);
    render({ ...SFTP, host_key: 'SHA256:autre' });
    expect(runButton().disabled).toBe(false);
    fireEvent.click(runButton());
    expect(await screen.findByTestId('connection-host-key-mismatch')).toBeTruthy();
    expect(screen.queryByTestId('connection-host-key-pin')).toBeNull();
  });

  it('sans /project/edit, le test n’est pas cliquable', async () => {
    stubFetch([
      { match: /\/me$/u, body: { id: 'usr_camille' } },
      { match: /\/permissions/u, body: ['/project/read'] },
    ]);
    render(SFTP, ['/project/read']);
    expect(runButton().disabled).toBe(true);
  });
});
