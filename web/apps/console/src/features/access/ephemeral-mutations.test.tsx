// SPDX-License-Identifier: Apache-2.0
import { useQueryClient, type QueryClient } from '@tanstack/react-query';
import { fireEvent, screen, waitFor } from '@testing-library/react';
import { useEffect } from 'react';
import { describe, expect, it, vi } from 'vitest';
import { z } from 'zod';
import { ResourceForm, type FieldSpec } from '@/components/patterns';
import { renderWithProviders } from '@/test/render';
import { EphemeralMutations } from './ephemeral-mutations';

const VALUE = 'valeur-factice-rotation';
const schema = z.object({ value: z.custom<string>((value) => typeof value === 'string' && value !== '') });
const fields: FieldSpec[] = [{ name: 'value', kind: 'secret', label: 'Valeur', required: true }];

/** Toutes les `variables` des mutations d'un cache, sérialisées : on y cherche la valeur saisie. */
const retained = (client: QueryClient) =>
  JSON.stringify(
    client
      .getMutationCache()
      .getAll()
      .map((mutation) => mutation.state.variables),
  );

function SecretForm({ onCreate }: { onCreate: () => Promise<void> }) {
  return (
    <ResourceForm
      mode="create"
      schema={schema}
      fields={fields}
      initialValues={{ value: '' }}
      onCreate={onCreate}
      testId="secret-form"
    />
  );
}

function Probe({ onClient }: { onClient: (client: QueryClient) => void }) {
  const client = useQueryClient();
  useEffect(() => {
    onClient(client);
  }, [client, onClient]);
  return null;
}

async function submit(container: HTMLElement, onCreate: ReturnType<typeof vi.fn>) {
  fireEvent.change(container.querySelector('#field-value')!, { target: { value: VALUE } });
  fireEvent.click(screen.getByTestId('secret-form-submit'));
  await waitFor(() => expect(onCreate).toHaveBeenCalledTimes(1));
}

describe('EphemeralMutations — la valeur saisie ne survit pas au formulaire', () => {
  it('témoin : sans lui, la mutation de ResourceForm garde la valeur APRÈS la fermeture du formulaire', async () => {
    const onCreate = vi.fn(async () => undefined);
    const { container, client, unmount } = renderWithProviders(<SecretForm onCreate={onCreate} />);
    await submit(container, onCreate);
    unmount();
    // C'est le défaut corrigé : 5 minutes de `gcTime` par défaut, la valeur en clair dedans.
    expect(retained(client)).toContain(VALUE);
  });

  it('avec lui : rien dans le cache de l’application, et plus rien nulle part une fois fermé', async () => {
    const onCreate = vi.fn(async () => undefined);
    const seen: QueryClient[] = [];
    const { container, client, unmount } = renderWithProviders(
      <EphemeralMutations>
        <Probe onClient={(inner) => seen.push(inner)} />
        <SecretForm onCreate={onCreate} />
      </EphemeralMutations>,
    );
    await submit(container, onCreate);
    const inner = seen.at(-1)!;
    expect(inner).not.toBe(client);
    // Les requêtes restent celles de l'application : même cache, rien n'est rechargé.
    expect(inner.getQueryCache()).toBe(client.getQueryCache());
    // Formulaire ouvert : la mutation est dans le cache à part, jamais dans celui de l'application.
    expect(retained(inner)).toContain(VALUE);
    expect(retained(client)).not.toContain(VALUE);

    unmount();
    await waitFor(() => expect(inner.getMutationCache().getAll()).toHaveLength(0));
    expect(retained(client)).not.toContain(VALUE);
  });
});
