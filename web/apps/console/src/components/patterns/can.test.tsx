// SPDX-License-Identifier: Apache-2.0
import { afterEach, describe, expect, it, vi } from 'vitest';
import { screen, waitFor } from '@testing-library/react';
import { renderWithProviders, stubFetch } from '@/test/render';
import { Button } from '@/components/ui/button';
import { Can } from './can';
import { matchesPermission } from './permissions';
import { PermissionsProvider } from './permissions-provider';

const ME = { match: /\/me$/, body: { id: 'usr_1', username: 'camille' } };
const action = () => (
  <Can permission="/job/grant" resource={{ type: 'job', id: 'job_1' }} mode="disable">
    <Button>grant</Button>
  </Can>
);

/** Toujours re-interroger le DOM : `Can` remonte un nouveau bouton quand le verdict change. */
const grantButton = () => screen.getByRole('button', { name: 'grant' }) as HTMLButtonElement;

afterEach(() => vi.unstubAllGlobals());

describe('Can — le garde-fou des actions', () => {
  it('hors PermissionsProvider, refuse tout (échec fermé)', () => {
    stubFetch([ME]);
    renderWithProviders(
      <Can permission="/job/grant" resource={{ type: 'job', id: 'job_1' }}>
        <Button>grant</Button>
      </Can>,
    );
    expect(screen.queryByRole('button', { name: 'grant' })).toBeNull();
  });

  it('masque l’action quand la permission manque', async () => {
    stubFetch([ME, { match: /\/permissions/, body: ['/job/read'] }]);
    renderWithProviders(
      <PermissionsProvider tenantId="t1">
        <Can permission="/job/grant" resource={{ type: 'job', id: 'job_1' }}>
          <Button>grant</Button>
        </Can>
      </PermissionsProvider>,
    );
    await waitFor(() => expect(globalThis.fetch).toHaveBeenCalled());
    expect(screen.queryByRole('button', { name: 'grant' })).toBeNull();
  });

  it('en mode disable, laisse le bouton visible mais non cliquable', async () => {
    stubFetch([ME, { match: /\/permissions/, body: ['/job/read'] }]);
    renderWithProviders(<PermissionsProvider tenantId="t1">{action()}</PermissionsProvider>);
    await waitFor(() => expect(grantButton().disabled).toBe(true));
  });

  it('rend l’action quand la permission est accordée', async () => {
    stubFetch([ME, { match: /\/permissions/, body: ['/job/read', '/job/grant'] }]);
    renderWithProviders(<PermissionsProvider tenantId="t1">{action()}</PermissionsProvider>);
    await waitFor(() => expect(grantButton().disabled).toBe(false));
  });

  it('501 feature_disabled sur /permissions : aucun RBAC côté backend, donc on autorise', async () => {
    stubFetch([
      ME,
      { match: /\/permissions/, status: 501, body: { code: 'feature_disabled', message: 'off' } },
    ]);
    renderWithProviders(<PermissionsProvider tenantId="t1">{action()}</PermissionsProvider>);
    await waitFor(() => expect(grantButton().disabled).toBe(false));
  });

  it('une erreur 500 sur /permissions refuse l’action', async () => {
    stubFetch([ME, { match: /\/permissions/, status: 500, body: { code: 'boom' } }]);
    renderWithProviders(<PermissionsProvider tenantId="t1">{action()}</PermissionsProvider>);
    await waitFor(() => expect(grantButton().disabled).toBe(true));
  });
});

describe('matchesPermission — les motifs que le backend rend réellement', () => {
  it('accorde tout avec « /* » (Tenant Administrator, mesuré : ["/*"])', () => {
    expect(matchesPermission(['/*'], '/project/create')).toBe(true);
    expect(matchesPermission(['/*'], '/role/delete')).toBe(true);
  });

  it('accorde une famille avec « /job/* » (Project Owner, mesuré : ["/*","/job/*","/project/*"])', () => {
    expect(matchesPermission(['/job/*', '/project/*'], '/job/run')).toBe(true);
    expect(matchesPermission(['/job/*'], '/workflow/run')).toBe(false);
  });

  it('reste exact sans joker', () => {
    expect(matchesPermission(['/job/read'], '/job/read')).toBe(true);
    expect(matchesPermission(['/job/read'], '/job/run')).toBe(false);
    expect(matchesPermission([], '/job/read')).toBe(false);
  });
});
