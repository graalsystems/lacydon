// SPDX-License-Identifier: Apache-2.0
import { fireEvent, screen, waitFor } from '@testing-library/react';
import { afterEach, beforeAll, describe, expect, it, vi } from 'vitest';
import { PermissionsProvider } from '@/components/patterns/permissions-provider';
import i18n from '@/i18n';
import { createTestQueryClient, renderWithProviders, seedPermissions } from '@/test/render';
import { MyTokensSection } from './my-tokens-section';
import type { PersonalToken } from './personal-tokens-api';
import { UserTokensSection } from './user-tokens-section';

const TENANT = 'energie-demo';
/** Fake value, without entropy: it only serves to follow where the token goes. */
const VALUE = 'gp1.energie-demo.dummy.xxxxxxxx';

const TOKEN: PersonalToken = {
  id: 'pt_one',
  name: 'nightly report',
  scopes: ['lake:query'],
  last_four: 'AbCd',
  created: '2026-11-13T08:00:00Z',
  expires: '2099-01-01T00:00:00Z',
};

type Call = { method: string; path: string; body?: unknown };

/**
 * A fake stateful API of the tokens; `refusal` answers every request with that status and code, `listCutAfterWrite`
 * makes a proxy answer 502 to every read of the list that follows a creation or a revocation.
 */
function fakeApi(
  initial: PersonalToken[],
  refusal?: { status: number; code: string },
  { listCutAfterWrite = false } = {},
) {
  let tokens = initial;
  const calls: Call[] = [];
  vi.stubGlobal(
    'fetch',
    vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
      const path = new URL(String(input), 'http://localhost').pathname.replace(/^\/api\/v1/u, '');
      const method = (init?.method ?? 'GET').toUpperCase();
      const body = typeof init?.body === 'string' ? (JSON.parse(init.body) as unknown) : undefined;
      calls.push({ method, path, body });
      const json = (status: number, payload: unknown) =>
        new Response(JSON.stringify(payload), {
          status,
          headers: {
            'Content-Type':
              status >= 400 ? 'application/vnd.graal.systems.v1.error+json' : 'application/json',
          },
        });
      if (refusal) return json(refusal.status, { code: refusal.code, message: 'refused' });
      if (method === 'GET') {
        if (listCutAfterWrite && calls.some((call) => call.method !== 'GET'))
          return new Response('<html>Bad Gateway</html>', {
            status: 502,
            headers: { 'Content-Type': 'text/html' },
          });
        return json(200, tokens);
      }
      if (method === 'POST') {
        const created = { ...TOKEN, id: 'pt_two', name: (body as { name: string }).name };
        tokens = [created, ...tokens];
        return json(201, { ...created, token: VALUE });
      }
      tokens = tokens.map((token) =>
        path.endsWith(`/${token.id}`) ? { ...token, revoked: '2026-11-16T08:00:00Z' } : token,
      );
      return new Response(null, { status: 204 });
    }),
  );
  return calls;
}

describe('personal tokens', () => {
  beforeAll(() => i18n.changeLanguage('en'));
  afterEach(() => vi.unstubAllGlobals());

  it('creates a token, shows its value once, and keeps it out of the cache', async () => {
    const calls = fakeApi([]);
    const { client } = renderWithProviders(<MyTokensSection tenantId={TENANT} />);
    fireEvent.change(await screen.findByTestId('personal-token-name'), {
      target: { value: '  my script  ' },
    });
    fireEvent.click(screen.getByTestId('personal-token-create'));

    expect((await screen.findByTestId('personal-token-value')).textContent).toBe(VALUE);
    expect(
      screen.getByText('Copy it now: it will not be shown again, and leaving this page loses it.'),
    ).toBeTruthy();
    expect(screen.getByTestId('personal-token-value-copy')).toBeTruthy();
    expect(calls.find((call) => call.method === 'POST')?.body).toEqual({
      name: 'my script',
      scopes: ['lake:query'],
      days: 30,
    });
    await screen.findByTestId('personal-token-pt_two');
    const cached = JSON.stringify([
      client
        .getQueryCache()
        .getAll()
        .map((query) => query.state.data),
      client
        .getMutationCache()
        .getAll()
        .map((mutation) => mutation.state),
    ]);
    expect(cached).not.toContain(VALUE);

    fireEvent.click(screen.getByTestId('personal-token-done'));
    expect(screen.queryByText(VALUE)).toBeNull();
  });

  it('keeps the value on screen when the list cannot be read again after the creation', async () => {
    const writeText = vi.fn(async () => undefined);
    vi.stubGlobal('navigator', { ...navigator, clipboard: { writeText } });
    const calls = fakeApi([TOKEN], undefined, { listCutAfterWrite: true });
    const { client } = renderWithProviders(<MyTokensSection tenantId={TENANT} />);
    fireEvent.change(await screen.findByTestId('personal-token-name'), { target: { value: 'script' } });
    fireEvent.click(screen.getByTestId('personal-token-create'));

    // the list has been asked again, and refused
    await waitFor(() => expect(calls.filter((call) => call.method === 'GET').length).toBe(2));
    await waitFor(() => expect(client.isFetching()).toBe(0));
    expect((await screen.findByTestId('personal-token-value')).textContent).toBe(VALUE);
    expect(screen.getByTestId('personal-tokens-stale')).toBeTruthy();
    fireEvent.click(screen.getByTestId('personal-token-value-copy'));
    await waitFor(() => expect(writeText).toHaveBeenCalledWith(VALUE));

    fireEvent.click(screen.getByTestId('personal-token-done'));
    expect(screen.queryByText(VALUE)).toBeNull();
    expect(screen.getByTestId('personal-token-form')).toBeTruthy();
    expect(screen.getByTestId('personal-token-pt_one')).toBeTruthy();
    expect(screen.getByTestId('personal-tokens-stale')).toBeTruthy();
  });

  it('loses the value when the screen is left: it is kept nowhere else', async () => {
    fakeApi([]);
    const first = renderWithProviders(<MyTokensSection tenantId={TENANT} />);
    fireEvent.change(await screen.findByTestId('personal-token-name'), { target: { value: 'script' } });
    fireEvent.click(screen.getByTestId('personal-token-create'));
    await screen.findByTestId('personal-token-value');
    first.unmount();

    renderWithProviders(<MyTokensSection tenantId={TENANT} />, { client: first.client });
    await screen.findByTestId('personal-token-form');
    expect(screen.queryByText(VALUE)).toBeNull();
  });

  it('says the longest lifetime once a longer one is refused', async () => {
    const calls = fakeApi([]);
    const answer = fetch;
    vi.stubGlobal(
      'fetch',
      vi.fn((input: RequestInfo | URL, init?: RequestInit) =>
        init?.method === 'POST'
          ? Promise.resolve(
              new Response(
                JSON.stringify({
                  code: 'PERSONAL_TOKEN_INVALID',
                  message: 'Personal token invalid: days: 1 to 90',
                }),
                { status: 400, headers: { 'Content-Type': 'application/vnd.graal.systems.v1.error+json' } },
              ),
            )
          : answer(input, init),
      ),
    );
    renderWithProviders(<MyTokensSection tenantId={TENANT} />);
    fireEvent.change(await screen.findByTestId('personal-token-name'), { target: { value: 'laptop' } });
    expect(screen.queryByTestId('personal-token-longest')).toBeNull();
    fireEvent.change(screen.getByTestId('personal-token-days'), { target: { value: '365' } });
    fireEvent.click(screen.getByTestId('personal-token-create'));
    const hint = await screen.findByTestId('personal-token-longest');
    expect(hint.textContent).toBe('A token lasts 90 days at most.');
    expect(screen.getByTestId('personal-token-error').textContent).toBe('Lifetime refused: 90 days at most.');
    expect(screen.getByTestId('personal-token-days').getAttribute('max')).toBe('90');
    expect(calls.length).toBeGreaterThan(0);
  });

  it('revokes only after a confirmation', async () => {
    const calls = fakeApi([TOKEN]);
    renderWithProviders(<MyTokensSection tenantId={TENANT} />);
    fireEvent.click(await screen.findByTestId('personal-token-pt_one-revoke'));
    expect(calls.some((call) => call.method === 'DELETE')).toBe(false);

    fireEvent.click(screen.getByTestId('personal-token-revoke-dialog-confirm'));
    await waitFor(() => expect(screen.getByTestId('personal-token-pt_one').dataset['state']).toBe('revoked'));
    expect(calls).toContainEqual({ method: 'DELETE', path: '/me/tokens/pt_one', body: undefined });
  });

  it('shows nothing when the installation has the feature off', async () => {
    const calls = fakeApi([], { status: 501, code: 'feature_disabled' });
    const { container, client } = renderWithProviders(<MyTokensSection tenantId={TENANT} />);
    await waitFor(() => expect(client.isFetching()).toBe(0));
    expect(calls.length).toBe(1);
    expect(container.textContent).toBe('');
  });

  it('says when this session cannot manage tokens', async () => {
    fakeApi([], { status: 403, code: 'PERSONAL_TOKEN_BROWSER_ONLY' });
    renderWithProviders(<MyTokensSection tenantId={TENANT} />);
    expect(await screen.findByTestId('personal-tokens-forbidden')).toBeTruthy();
    expect(screen.queryByTestId('personal-token-form')).toBeNull();
  });

  const admin = (granted: string[]) =>
    seedPermissions(createTestQueryClient(), {
      tenantId: TENANT,
      resource: { type: 'tenant', id: TENANT },
      granted,
    });

  const userTokens = (granted: string[]) =>
    renderWithProviders(
      <PermissionsProvider tenantId={TENANT}>
        <UserTokensSection tenantId={TENANT} userId="usr_1" />
      </PermissionsProvider>,
      { client: admin(granted) },
    );

  it('an administrator sees names and dates of a user, and revokes', async () => {
    const calls = fakeApi([{ ...TOKEN, scopes: undefined, last_four: undefined }]);
    userTokens(['/tenant/admin']);
    expect(await screen.findByText('nightly report')).toBeTruthy();
    expect(screen.queryByTestId('personal-token-form')).toBeNull();
    fireEvent.click(screen.getByTestId('personal-token-pt_one-revoke'));
    fireEvent.click(screen.getByTestId('personal-token-revoke-dialog-confirm'));
    await waitFor(() =>
      expect(calls).toContainEqual({
        method: 'DELETE',
        path: '/users/usr_1/tokens/pt_one',
        body: undefined,
      }),
    );
  });

  it('an administrator keeps the list when it cannot be read again after a revocation', async () => {
    fakeApi([TOKEN], undefined, { listCutAfterWrite: true });
    userTokens(['/tenant/admin']);
    fireEvent.click(await screen.findByTestId('personal-token-pt_one-revoke'));
    fireEvent.click(screen.getByTestId('personal-token-revoke-dialog-confirm'));
    expect(await screen.findByTestId('personal-tokens-stale')).toBeTruthy();
    expect(screen.getByTestId('personal-token-pt_one')).toBeTruthy();
  });

  it('someone who is not an administrator sees nothing and asks for nothing', () => {
    const calls = fakeApi([TOKEN]);
    const { container } = userTokens([]);
    expect(container.textContent).toBe('');
    expect(calls).toEqual([]);
  });
});
