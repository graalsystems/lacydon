// SPDX-License-Identifier: Apache-2.0
import { fireEvent, screen, waitFor, within } from '@testing-library/react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { PermissionsProvider } from '@/components/patterns/permissions-provider';
import i18n from '@/i18n';
import { createTestQueryClient, renderWithProviders, seedPermissions } from '@/test/render';
import type { ContractIdentityProvider } from '../access-api';
import type { ScimConfiguration } from './scim-api';
import { ScimProvisioningSection } from './scim-section';

const TENANT = 'energie-demo';
const PATH = `/api/v1/scim/v2/${TENANT}`;
/** Valeur factice, sans entropie : elle ne sert qu'à suivre où le jeton passe. */
const TOKEN = 'graal_scim_jeton-factice-du-test-AbCd';
const OTHER_TOKEN = 'graal_scim_jeton-factice-suivant-WxYz';

const PROVIDERS: ContractIdentityProvider[] = [
  { id: 'idp_entra', type: 'microsoft', name: 'Entra ID' },
  { id: 'idp_annuaire_ad', type: 'active-directory', name: 'Annuaire interne (AD)' },
];

const ARMED: ScimConfiguration = {
  tenant_id: TENANT,
  armed: true,
  path: PATH,
  url: `https://app.example.test${PATH}`,
  identity_provider_id: 'idp_entra',
  token_last4: 'Q7xK',
  created: '2026-11-13T08:00:00Z',
  updated: '2026-11-13T08:00:00Z',
  token_rotated: '2026-11-13T08:00:00Z',
  last_used: '2026-11-16T07:20:00Z',
};
const DISARMED: ScimConfiguration = { tenant_id: TENANT, armed: false, path: PATH };

type Reply = { status: number; body?: unknown };
type Calls = { method: string; path: string }[];

/**
 * Une fausse API de la configuration SCIM, à ÉTAT (le `stubFetch` commun ne regarde pas la méthode) : `GET` rend la
 * configuration courante, `POST …/token` rend un jeton et arme, `DELETE` désarme. `first` impose la réponse du
 * premier `GET` (403, 501).
 */
function fakeScim(
  initial: ScimConfiguration,
  { first, tokens = [TOKEN, OTHER_TOKEN] }: { first?: Reply; tokens?: string[] } = {},
) {
  let current = initial;
  let pendingFirst = first;
  const queue = [...tokens];
  const calls: Calls = [];
  const json = (reply: Reply) =>
    reply.status === 204
      ? new Response(null, { status: 204 })
      : new Response(JSON.stringify(reply.body ?? {}), {
          status: reply.status,
          headers: {
            'Content-Type':
              reply.status >= 400 ? 'application/vnd.graal.systems.v1.error+json' : 'application/json',
          },
        });
  vi.stubGlobal(
    'fetch',
    vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
      const path = new URL(String(input), 'http://localhost').pathname.replace(/^\/api\/v1/u, '');
      const method = (init?.method ?? 'GET').toUpperCase();
      calls.push({ method, path });
      if (path === '/scim/configuration' && method === 'GET') {
        if (pendingFirst) {
          const reply = pendingFirst;
          pendingFirst = undefined;
          return json(reply);
        }
        return json({ status: 200, body: current });
      }
      if (path === '/scim/configuration/token' && method === 'POST') {
        const token = queue.shift() ?? TOKEN;
        current = {
          ...current,
          armed: true,
          token_last4: token.slice(-4),
          token_rotated: '2026-11-16T08:00:00Z',
        };
        return json({ status: 200, body: { token, configuration: current } });
      }
      if (path === '/scim/configuration' && method === 'DELETE') {
        current = { tenant_id: TENANT, armed: false, path: PATH };
        return json({ status: 204 });
      }
      if (path === '/scim/configuration' && method === 'PUT') {
        const body = JSON.parse(String(init?.body ?? '{}')) as { identity_provider_id: string | null };
        if (body.identity_provider_id === 'idp_annuaire_ad')
          return json({
            status: 400,
            body: {
              code: 'SCIM_IDENTITY_PROVIDER_INVALID',
              message: 'Identity provider idp_annuaire_ad can not be…',
            },
          });
        const { identity_provider_id: _dropped, ...rest } = current;
        current = body.identity_provider_id
          ? { ...rest, identity_provider_id: body.identity_provider_id }
          : rest;
        return json({ status: 200, body: current });
      }
      return json({ status: 404, body: { code: 'NOT_FOUND' } });
    }),
  );
  return { calls, scimCalls: () => calls.filter((call) => call.path.startsWith('/scim')) };
}

function render(granted: string[] = ['/tenant/admin']) {
  const client = seedPermissions(createTestQueryClient(), {
    tenantId: TENANT,
    resource: { type: 'tenant', id: TENANT },
    granted,
  });
  return renderWithProviders(
    <PermissionsProvider tenantId={TENANT}>
      <ScimProvisioningSection tenantId={TENANT} providers={PROVIDERS} />
    </PermissionsProvider>,
    { client },
  );
}

/** Tout ce que le cache de requêtes ET celui des mutations retiennent, sérialisé. */
const cached = (client: ReturnType<typeof createTestQueryClient>) =>
  JSON.stringify([
    client
      .getQueryCache()
      .getAll()
      .map((query) => query.state.data),
    client
      .getMutationCache()
      .getAll()
      .map((mutation) => mutation.state.data),
  ]);

afterEach(() => vi.unstubAllGlobals());

describe('Provisionnement SCIM — section des fournisseurs d’identité (ADR 0121, §6)', () => {
  it('armé : état, URL du locataire à copier, quatre derniers caractères, dernier usage, consigne Entra — jamais le jeton', async () => {
    fakeScim(ARMED);
    render();
    const state = await screen.findByTestId('scim-state');
    expect(state.getAttribute('data-armed')).toBe('true');
    expect(screen.getByTestId('scim-url-value').textContent).toContain(`https://app.example.test${PATH}`);
    expect(within(screen.getByTestId('scim-url-value')).getByRole('button')).toBeTruthy();
    expect(screen.getByTestId('scim-token-last4').textContent).toBe('••••Q7xK');
    expect(screen.getByTestId('scim-last-used').textContent).not.toContain('Jamais');
    expect(screen.queryByTestId('scim-token-reveal')).toBeNull();
    const entra = screen.getByTestId('scim-entra').textContent ?? '';
    expect(entra).toContain('objectId → externalId');
    expect(entra).toContain(i18n.t('access.scim.entra.steps.scope'));
    expect(entra).toContain(i18n.t('access.scim.entra.steps.provisioning'));
    expect(screen.getByTestId('scim-disarm')).toBeTruthy();
  });

  it('sans `url` du serveur : l’URL du locataire est l’origine de la console + le chemin (même hôte, ADR 0006)', async () => {
    const { url: _url, ...withoutUrl } = ARMED;
    fakeScim(withoutUrl);
    render();
    expect((await screen.findByTestId('scim-url-value')).textContent).toContain(
      `${window.location.origin}${PATH}`,
    );
  });

  it('créer le jeton : montré UNE fois (jamais dans le cache), puis masqué — il ne reste que ses 4 derniers caractères', async () => {
    const api = fakeScim(DISARMED);
    const { client } = render();
    expect((await screen.findByTestId('scim-state')).getAttribute('data-armed')).toBe('false');
    expect(screen.queryByTestId('scim-disarm')).toBeNull();
    expect(screen.getByTestId('scim-identity-provider-none')).toBeTruthy();

    // Pas de confirmation pour un PREMIER jeton : aucun ancien ne cesse.
    fireEvent.click(screen.getByTestId('scim-rotate'));
    expect(screen.queryByTestId('scim-rotate-dialog')).toBeNull();
    expect((await screen.findByTestId('scim-token-secret')).textContent).toBe(TOKEN);
    expect(screen.getByTestId('scim-token-reveal').textContent).toContain(i18n.t('access.scim.token.once'));
    expect(api.scimCalls().filter((call) => call.method === 'POST')).toHaveLength(1);
    await waitFor(() => expect(screen.getByTestId('scim-state').getAttribute('data-armed')).toBe('true'));
    // Le jeton vit dans l'état local de la section, pas dans le cache des requêtes ni des mutations.
    expect(cached(client)).not.toContain(TOKEN);
    expect(cached(client)).toContain('AbCd');

    fireEvent.click(screen.getByTestId('scim-token-done'));
    expect(screen.queryByTestId('scim-token-secret')).toBeNull();
    expect(document.body.textContent).not.toContain(TOKEN);
    expect(screen.getByTestId('scim-token-last4').textContent).toBe('••••AbCd');
  });

  it('faire tourner le jeton : confirmation d’abord (l’ancien cesse aussitôt), rien n’est envoyé avant', async () => {
    const api = fakeScim(ARMED, { tokens: [OTHER_TOKEN] });
    render();
    fireEvent.click(await screen.findByTestId('scim-rotate'));
    const dialog = await screen.findByTestId('scim-rotate-dialog');
    expect(dialog.textContent).toContain(i18n.t('access.scim.token.rotateConfirm'));
    expect(api.scimCalls().filter((call) => call.method === 'POST')).toHaveLength(0);

    fireEvent.click(screen.getByTestId('scim-rotate-dialog-confirm'));
    expect((await screen.findByTestId('scim-token-secret')).textContent).toBe(OTHER_TOKEN);
    expect(api.scimCalls().filter((call) => call.method === 'POST')).toEqual([
      { method: 'POST', path: '/scim/configuration/token' },
    ]);
    await waitFor(() => expect(screen.queryByTestId('scim-rotate-dialog')).toBeNull());
  });

  it('faire tourner puis annuler : aucun appel, l’ancien jeton reste', async () => {
    const api = fakeScim(ARMED);
    render();
    fireEvent.click(await screen.findByTestId('scim-rotate'));
    const dialog = await screen.findByTestId('scim-rotate-dialog');
    fireEvent.click(within(dialog).getByRole('button', { name: i18n.t('common.cancel') }));
    await waitFor(() => expect(screen.queryByTestId('scim-rotate-dialog')).toBeNull());
    expect(api.scimCalls().filter((call) => call.method === 'POST')).toHaveLength(0);
    expect(screen.getByTestId('scim-token-last4').textContent).toBe('••••Q7xK');
  });

  it('désarmer : confirmation, `DELETE`, puis l’état relu est « non armé »', async () => {
    const api = fakeScim(ARMED);
    render();
    fireEvent.click(await screen.findByTestId('scim-disarm'));
    const dialog = await screen.findByTestId('scim-disarm-dialog');
    expect(dialog.textContent).toContain(i18n.t('access.scim.disarm.confirm'));
    expect(api.scimCalls().filter((call) => call.method === 'DELETE')).toHaveLength(0);

    fireEvent.click(screen.getByTestId('scim-disarm-dialog-confirm'));
    await waitFor(() => expect(screen.getByTestId('scim-state').getAttribute('data-armed')).toBe('false'));
    expect(api.scimCalls().filter((call) => call.method === 'DELETE')).toHaveLength(1);
    expect(screen.queryByTestId('scim-token-last4')).toBeNull();
    expect(screen.queryByTestId('scim-disarm')).toBeNull();
  });

  it('403 malgré le droit affiché : une ligne, pas de geste', async () => {
    fakeScim(ARMED, {
      first: {
        status: 403,
        body: { code: 'UNAUTHORIZED', message: 'You need at one of the following action' },
      },
    });
    render();
    expect((await screen.findByTestId('scim-forbidden')).textContent).toBe(i18n.t('access.scim.forbidden'));
    expect(screen.queryByTestId('scim-rotate')).toBeNull();
    expect(document.body.textContent).not.toContain('You need');
  });

  it('501 `feature_disabled` : « désactivé sur cette installation », pas de geste', async () => {
    fakeScim(ARMED, { first: { status: 501, body: { code: 'feature_disabled', message: 'off' } } });
    render();
    expect((await screen.findByTestId('scim-disabled')).textContent).toContain(
      i18n.t('access.scim.disabled.description'),
    );
    expect(screen.queryByTestId('scim-rotate')).toBeNull();
  });

  it('sans `/tenant/admin` : la section n’existe pas, et la configuration n’est pas demandée', async () => {
    const api = fakeScim(ARMED);
    render(['/identity-provider/create']);
    // Laisse passer un tour : le verdict est déjà en cache, rien ne doit partir.
    await new Promise((resolve) => setTimeout(resolve, 20));
    expect(screen.queryByTestId('scim-section')).toBeNull();
    expect(api.scimCalls()).toEqual([]);
  });
});
