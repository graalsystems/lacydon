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
const SECRET = 'gk1.energie-demo.key_neuve.SsecretFactice0123456789';
const LISTED = {
  id: 'key_ancienne',
  project_id: PROJECT,
  name: 'job-resume',
  prefix: 'gk1.energie-demo.key_ancienne',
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
          id: 'key_neuve',
          name: 'job-essai',
          prefix: 'gk1.energie-demo.key_neuve',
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

describe('clés de la passerelle : la clé ne s’affiche qu’une fois', () => {
  it('créée, elle est montrée avec Copier et l’avertissement ; fermée, elle n’existe plus nulle part', async () => {
    stub();
    // Droits et liste en cache : l'écran est armé dès le premier rendu, sans attendre la chaîne
    // `/me` → `/permissions` → `Can` contre l'échéance d'horloge d'un `waitFor` (1 s, dépassée sur
    // une CI chargée).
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
    // La liste ne montre que préfixe…quatre derniers caractères.
    screen.getByText('job-resume');
    expect(screen.getAllByTestId('llm-key-hint')[0]?.textContent).toBe('gk1.energie-demo.key_ancienne…7Q2x');

    const create = screen.getByTestId('resource-list-primary-action');
    expect(create.hasAttribute('disabled')).toBe(false);
    fireEvent.click(create);
    const form = screen.getByTestId('llm-key-form');
    fireEvent.change(form.querySelector('#field-name')!, { target: { value: 'job-essai' } });
    fireEvent.click(screen.getByTestId('llm-key-form-submit'));

    expect((await screen.findByTestId('llm-key-secret')).textContent).toBe(SECRET);
    expect(screen.getByTestId('llm-key-copy')).toBeTruthy();
    expect(screen.getByTestId('llm-key-reveal').textContent).toContain(i18n.t('ai.keys.reveal.once'));
    // L'exemple de commande ne contient pas la clé : elle est lue sur l'entrée standard.
    expect(screen.getByTestId('llm-key-snippet').textContent).not.toContain(SECRET);

    // Ni le cache des requêtes ni celui des mutations ne gardent la clé.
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
    expect(cached).not.toContain('SsecretFactice');

    fireEvent.click(screen.getByTestId('llm-key-done'));
    await waitFor(() => expect(screen.queryByTestId('llm-key-secret')).toBeNull());
    expect(document.body.textContent).not.toContain(SECRET);
    // La nouvelle clé est listée, masquée.
    await waitFor(() =>
      expect(screen.getAllByTestId('llm-key-hint').map((node) => node.textContent)).toContain(
        'gk1.energie-demo.key_neuve…6789',
      ),
    );
    // Délai propre à CE test, pas d'attente : ~560 ms de calcul à vide (dont ~250 ms de premier
    // rendu à froid de la liste), donc au-delà des 5 s par défaut quand le cœur est très partagé.
    // Mesuré le 2026-10-15, 30 processus à froid, `taskset -c 0` + 16 boucles CPU (~17x) :
    // 4,98 à 7,68 s (médiane ~6,1 s) ; à ~9x : jusqu'à 3,99 s. 7,68 s × 1,5 ≈ 11,5 s, arrondi à 12 s.
  }, 12_000);

  it('l’exemple de commande lit la clé sur l’entrée standard', () => {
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
