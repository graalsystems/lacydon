// SPDX-License-Identifier: Apache-2.0
import { fireEvent, screen, within } from '@testing-library/react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { PermissionsProvider } from '@/components/patterns';
import { resetRuntimeEnv } from '@/lib/env';
import { createTestQueryClient, renderWithProviders, seedPermissions, stubFetch } from '@/test/render';
import { InfrastructureCheckPanel } from './infrastructure-check';

const ID = 'inf_cluster_client';

/** Droit d'édition en cache avant le rendu : « Vérifier les droits » est armé dès le premier rendu. */
const render = (granted = ['/infrastructure/edit'], mode = 'kubeconfig') =>
  renderWithProviders(
    <PermissionsProvider tenantId="energie-demo">
      <InfrastructureCheckPanel infrastructureId={ID} mode={mode} />
    </PermissionsProvider>,
    {
      client: seedPermissions(createTestQueryClient(), {
        tenantId: 'energie-demo',
        resource: { type: 'infrastructure', id: ID },
        granted,
      }),
    },
  );

const run = () => screen.getByTestId('infrastructure-check-run') as HTMLButtonElement;

const CHECKS = [
  { verb: 'create', resource: 'pods', group: '', allowed: true, required: true },
  { verb: 'get', resource: 'pods/log', group: '', allowed: true, required: true },
  { verb: 'create', resource: 'deployments', group: 'apps', allowed: false, required: false, reason: 'RBAC' },
];

describe('infrastructure — « Vérifier les droits » (POST …/check)', () => {
  afterEach(() => {
    resetRuntimeEnv();
    vi.unstubAllGlobals();
  });

  it('verdict prêt : badge « Prêt », apiserver et namespace effectifs, un droit par ligne', async () => {
    stubFetch([
      {
        match: /\/check$/u,
        body: { namespace: 'graal-runs', server: 'https://api.client.fr:6443', checks: CHECKS, ready: true },
      },
    ]);
    render();
    expect(screen.getByText('No check run yet.')).toBeTruthy();
    expect(run().disabled).toBe(false);
    fireEvent.click(run());
    const result = await screen.findByTestId('infrastructure-check-result');
    expect(result.querySelector('[data-status="ready"]')).toBeTruthy();
    expect(within(result).getByText('graal-runs')).toBeTruthy();
    expect(within(result).getByText('https://api.client.fr:6443')).toBeTruthy();
    const rights = screen.getByTestId('infrastructure-check-rights');
    expect(within(rights).getByText('deployments.apps')).toBeTruthy();
    expect(rights.querySelectorAll('[data-allowed="true"]')).toHaveLength(2);
    expect(rights.querySelectorAll('[data-allowed="false"]')).toHaveLength(1);
    // POST sans corps, à la bonne adresse.
    const calls = (fetch as unknown as { mock: { calls: [RequestInfo, RequestInit][] } }).mock.calls;
    const post = calls.find(([url]) => String(url).endsWith('/check'));
    expect(post?.[1].method).toBe('POST');
    expect(String(post?.[0])).toMatch(/\/infrastructures\/inf_cluster_client\/check$/u);
  });

  it('verdict incomplet : badge « Droits insuffisants », le droit requis refusé et sa raison', async () => {
    stubFetch([
      {
        match: /\/check$/u,
        body: {
          namespace: 'graal-run',
          server: 'https://10.43.0.1:443',
          checks: [
            ...CHECKS,
            {
              verb: 'get',
              resource: 'serviceaccounts',
              group: '',
              name: 'graal-run',
              allowed: false,
              required: true,
              reason: 'absent',
            },
          ],
          ready: false,
        },
      },
    ]);
    render();
    fireEvent.click(run());
    const result = await screen.findByTestId('infrastructure-check-result');
    expect(result.querySelector('[data-status="insufficient"]')).toBeTruthy();
    const rights = screen.getByTestId('infrastructure-check-rights');
    expect(within(rights).getByText('serviceaccounts graal-run')).toBeTruthy();
    expect(within(rights).getByText('absent')).toBeTruthy();
  });

  it('400 KUBECONFIG_UNREACHABLE : message traduit, pas le texte brut du contrat', async () => {
    stubFetch([
      {
        match: /\/check$/u,
        status: 400,
        contentType: 'application/vnd.graal.systems.v1.error+json',
        body: {
          code: 'KUBECONFIG_UNREACHABLE',
          message:
            'The Kubernetes API server https://10.0.0.1:6443 cannot be used with this kubeconfig: Unauthorized',
        },
      },
    ]);
    render();
    fireEvent.click(run());
    const alert = await screen.findByTestId('infrastructure-check-error');
    // Le texte traduit (« The API server … »), pas le message brut du contrat (« The Kubernetes API server … »).
    expect(alert.textContent).toContain('Check failed');
    expect(alert.textContent).toContain(
      'The API server https://10.0.0.1:6443 cannot be used with this kubeconfig',
    );
    expect(alert.textContent).not.toContain('Kubernetes API server');
    expect(screen.queryByTestId('infrastructure-check-result')).toBeNull();
  });

  it('sans /infrastructure/edit : le bouton reste visible, grisé', () => {
    stubFetch([]);
    render([]);
    expect(run().disabled).toBe(true);
  });

  it('sans session d’admin plateforme, cible in-cluster : vérification réservée à la plateforme, bouton grisé', () => {
    stubFetch([]);
    render(['/infrastructure/edit'], 'in-cluster');
    expect(run().disabled).toBe(true);
    expect(screen.getByTestId('infrastructure-check-platform-only')).toBeTruthy();
  });
});
