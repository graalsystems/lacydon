// SPDX-License-Identifier: Apache-2.0
import { useQueryClient, type QueryClient } from '@tanstack/react-query';
import { fireEvent, screen, waitFor } from '@testing-library/react';
import { useEffect } from 'react';
import { describe, expect, it, vi } from 'vitest';
import { z } from 'zod';
import { ResourceForm, type FieldSpec } from '@/components/patterns';
import { renderWithProviders } from '@/test/render';
import { EphemeralMutations } from './ephemeral-mutations';

const VALUE = 'dummy-value-rotation';
const schema = z.object({ value: z.custom<string>((value) => typeof value === 'string' && value !== '') });
const fields: FieldSpec[] = [{ name: 'value', kind: 'secret', label: 'Valeur', required: true }];

/** All the `variables` of the mutations of a cache, serialized: we look for the typed value in them. */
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

describe('EphemeralMutations — the typed value does not survive the form', () => {
  it('control: without it, ResourceForm’s mutation keeps the value AFTER the form is closed', async () => {
    const onCreate = vi.fn(async () => undefined);
    const { container, client, unmount } = renderWithProviders(<SecretForm onCreate={onCreate} />);
    await submit(container, onCreate);
    unmount();
    // This is the fixed defect: 5 minutes of default `gcTime`, the clear value inside.
    expect(retained(client)).toContain(VALUE);
  });

  it('with it: nothing in the application cache, and nothing anywhere once closed', async () => {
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
    // Queries remain those of the application: same cache, nothing is reloaded.
    expect(inner.getQueryCache()).toBe(client.getQueryCache());
    // Form open: the mutation is in the separate cache, never in the application's one.
    expect(retained(inner)).toContain(VALUE);
    expect(retained(client)).not.toContain(VALUE);

    unmount();
    await waitFor(() => expect(inner.getMutationCache().getAll()).toHaveLength(0));
    expect(retained(client)).not.toContain(VALUE);
  });
});
