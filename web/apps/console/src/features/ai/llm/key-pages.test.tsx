// SPDX-License-Identifier: Apache-2.0
import { fireEvent, screen, waitFor } from '@testing-library/react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { PermissionsProvider } from '@/components/patterns/permissions-provider';
import i18n from '@/i18n';
import { createTestQueryClient, renderWithProviders, seedPermissions } from '@/test/render';
import { chatCompletionsCommand, ProjectKeysPage } from './key-pages';
import { llmKeysQuery, type LlmKey } from './llm-api';

const TENANT = 'energie-demo';
const PROJECT = 'prj_conso';
const SECRET = 'gk1.energie-demo.key_new.SsecretDummy0123456789';
const LISTED = {
  id: 'key_old',
  project_id: PROJECT,
  name: 'job-resume',
  prefix: 'gk1.energie-demo.key_old',
  last_four: '7Q2x',
  created: '2026-10-01T08:00:00Z',
  revoked: null,
};

function stub() {
  let keys: unknown[] = [LISTED];
  vi.stubGlobal(
    'fetch',
    vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
      const url = new URL(String(input), 'http://localhost');
      const method = init?.method ?? 'GET';
      const ok = (body: unknown, status = 200) =>
        new Response(JSON.stringify(body), { status, headers: { 'Content-Type': 'application/json' } });
      if (url.pathname.endsWith('/llm/keys') && method === 'POST') {
        const created = {
          ...LISTED,
          id: 'key_new',
          name: 'trial-job',
          prefix: 'gk1.energie-demo.key_new',
          last_four: '6789',
        };
        keys = [...keys, created];
        return ok({ ...created, key: SECRET }, 201);
      }
      if (url.pathname.endsWith('/llm/keys')) return ok(keys);
      if (url.pathname.endsWith('/llm/usages')) return ok([]);
      if (url.pathname.endsWith('/projects')) return ok([]);
      if (url.pathname.endsWith('/me')) return ok({ id: 'usr_camille' });
      if (url.pathname.endsWith('/permissions')) return ok(['/llm/admin']);
      return ok({}, 404);
    }),
  );
}

afterEach(() => vi.unstubAllGlobals());

describe('gateway keys: the key is shown only once', () => {
  it('created, it is shown with Copy and the warning; closed, it no longer exists anywhere', async () => {
    stub();
    // Permissions and list cached: the screen is armed from the first render, without waiting for the chain
    // `/me` → `/permissions` → `Can` against the clock deadline of a `waitFor` (1 s, exceeded on
    // loaded CI).
    const client = seedPermissions(createTestQueryClient(), {
      tenantId: TENANT,
      resource: { type: 'project', id: PROJECT },
      granted: ['/llm/admin'],
    });
    client.setQueryData(llmKeysQuery(TENANT, PROJECT).queryKey, [LISTED] as LlmKey[]);
    renderWithProviders(
      <PermissionsProvider tenantId={TENANT}>
        <ProjectKeysPage tenantId={TENANT} projectId={PROJECT} />
      </PermissionsProvider>,
      { client },
    );
    // The list only shows prefix…last four characters.
    screen.getByText('job-resume');
    expect(screen.getAllByTestId('llm-key-hint')[0]?.textContent).toBe('gk1.energie-demo.key_old…7Q2x');

    const create = screen.getByTestId('resource-list-primary-action');
    expect(create.hasAttribute('disabled')).toBe(false);
    fireEvent.click(create);
    const form = screen.getByTestId('llm-key-form');
    fireEvent.change(form.querySelector('#field-name')!, { target: { value: 'trial-job' } });
    fireEvent.click(screen.getByTestId('llm-key-form-submit'));

    expect((await screen.findByTestId('llm-key-secret')).textContent).toBe(SECRET);
    expect(screen.getByTestId('llm-key-copy')).toBeTruthy();
    expect(screen.getByTestId('llm-key-reveal').textContent).toContain(i18n.t('ai.keys.reveal.once'));
    // The command example does not contain the key: it is read from standard input.
    expect(screen.getByTestId('llm-key-snippet').textContent).not.toContain(SECRET);

    // Neither the query cache nor the mutation cache keeps the key.
    const cached = JSON.stringify([
      client
        .getQueryCache()
        .getAll()
        .map((query) => query.state.data),
      client
        .getMutationCache()
        .getAll()
        .map((mutation) => mutation.state.data),
    ]);
    expect(cached).not.toContain('SsecretDummy');

    fireEvent.click(screen.getByTestId('llm-key-done'));
    await waitFor(() => expect(screen.queryByTestId('llm-key-secret')).toBeNull());
    expect(document.body.textContent).not.toContain(SECRET);
    // The new key is listed, masked.
    await waitFor(() =>
      expect(screen.getAllByTestId('llm-key-hint').map((node) => node.textContent)).toContain(
        'gk1.energie-demo.key_new…6789',
      ),
    );
    // A timeout specific to THIS test, not a wait: ~560 ms of computation when idle (of which ~250 ms of first
    // cold render of the list), hence beyond the default 5 s when the core is heavily shared.
    // Measured on 2026-10-15, 30 cold processes, `taskset -c 0` + 16 CPU loops (~17x):
    // 4.98 to 7.68 s (median ~6.1 s); at ~9x: up to 3.99 s. 7.68 s × 1.5 ≈ 11.5 s, rounded to 12 s.
  }, 12_000);

  it('the example command reads the key from standard input', () => {
    const command = chatCompletionsCommand(
      '/api/v1',
      'https://graal.example',
      'energie-demo',
      'mistral-small',
    );
    expect(command).toContain('read -rs GRAAL_LLM_KEY');
    expect(command).toContain('https://graal.example/api/v1/llm/v1/chat/completions');
    expect(command).toContain('Bearer $GRAAL_LLM_KEY');
  });
});
