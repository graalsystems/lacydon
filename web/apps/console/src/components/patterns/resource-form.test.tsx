// SPDX-License-Identifier: Apache-2.0
import { ApiError, type JsonPatchOperation } from '@graal/api';
import { fireEvent, screen, waitFor } from '@testing-library/react';
import { describe, expect, it, vi } from 'vitest';
import { z } from 'zod';
import { renderWithProviders } from '@/test/render';
import { ResourceForm } from './resource-form';
import type { FieldSpec } from './form/field-spec';

const schema = z.object({
  name: z.custom<string>((value) => typeof value === 'string' && value.trim().length > 0, 'required'),
});

const fields: FieldSpec[] = [
  { name: 'name', kind: 'text', label: 'Nom', required: true },
  { name: 'description', kind: 'text', label: 'Description' },
];

const original = { id: 'job_1', name: 'conso', description: 'before', timeout_seconds: 3600 };

describe('ResourceForm', () => {
  it('blocks submission and shows the field error when the schema refuses', async () => {
    const onCreate = vi.fn();
    renderWithProviders(
      <ResourceForm
        mode="create"
        schema={schema}
        fields={fields}
        initialValues={{ name: '', description: '' }}
        onCreate={onCreate}
      />,
    );
    fireEvent.click(screen.getByTestId('resource-form-submit'));
    await waitFor(() => expect(screen.getAllByRole('alert').length).toBeGreaterThan(0));
    expect(onCreate).not.toHaveBeenCalled();
  });

  it('a required choice, once made, does not say it is required', async () => {
    // jsdom has neither; the list asks for both when it opens.
    Element.prototype.scrollIntoView = vi.fn();
    Element.prototype.hasPointerCapture = vi.fn(() => false);
    renderWithProviders(
      <ResourceForm
        mode="create"
        schema={z.object({ kind: z.custom((value) => value !== '', 'required') })}
        fields={[
          {
            name: 'kind',
            kind: 'select',
            label: 'Kind',
            required: true,
            options: [{ value: 'a', label: 'First' }],
          },
        ]}
        initialValues={{ kind: '' }}
        onCreate={vi.fn()}
      />,
    );
    const choice = screen.getByRole('combobox');
    fireEvent.keyDown(choice, { key: 'Enter' });
    fireEvent.keyDown(await screen.findByRole('option', { name: 'First' }), { key: 'Enter' });
    await waitFor(() => expect(choice.textContent).toContain('First'));
    expect(choice.getAttribute('aria-invalid')).toBeNull();
    expect(screen.queryByRole('alert')).toBeNull();
  });

  it('in edit mode, sends NO request when nothing changed', async () => {
    const onPatch = vi.fn(async () => undefined);
    renderWithProviders(
      <ResourceForm
        mode="edit"
        original={original}
        schema={schema}
        fields={fields}
        initialValues={{ name: 'conso', description: 'before' }}
        toPayload={(values) => ({ ...original, name: values['name'], description: values['description'] })}
        onPatch={onPatch}
      />,
    );
    fireEvent.click(screen.getByTestId('resource-form-submit'));
    await waitFor(() => expect(screen.getByTestId('resource-form')).toBeTruthy());
    expect(onPatch).not.toHaveBeenCalled();
  });

  it('in edit mode, sends a minimal RFC 6902 JSON Patch', async () => {
    let captured: JsonPatchOperation[] = [];
    renderWithProviders(
      <ResourceForm
        mode="edit"
        original={original}
        schema={schema}
        fields={fields}
        initialValues={{ name: 'conso', description: 'before' }}
        toPayload={(values) => ({ ...original, name: values['name'], description: values['description'] })}
        onPatch={async (operations) => {
          captured = operations;
        }}
      />,
    );
    fireEvent.change(screen.getByLabelText(/Description/), { target: { value: 'après' } });
    fireEvent.click(screen.getByTestId('resource-form-submit'));
    await waitFor(() => expect(captured.length).toBe(1));
    expect(captured).toEqual([{ op: 'replace', path: '/description', value: 'après' }]);
  });

  it('shows a 501 feature_disabled in a neutral tone, not as a red error', async () => {
    renderWithProviders(
      <ResourceForm
        mode="create"
        schema={schema}
        fields={fields}
        initialValues={{ name: 'ok', description: '' }}
        onCreate={async () => {
          throw new ApiError(501, { code: 'feature_disabled', reason: 'Disabled.' });
        }}
      />,
    );
    fireEvent.click(screen.getByTestId('resource-form-submit'));
    const banner = await screen.findByTestId('resource-form-error');
    expect(banner.getAttribute('data-kind')).toBe('unavailable');
    expect(banner.textContent).toContain('Disabled.');
  });

  it('a 403 is told by the translated text, without the raw contract message', async () => {
    renderWithProviders(
      <ResourceForm
        mode="create"
        schema={schema}
        fields={fields}
        initialValues={{ name: 'ok', description: '' }}
        onCreate={async () => {
          throw new ApiError(403, {
            code: 'UNAUTHORIZED',
            message: 'You need at one of the following action: /user/create on tenant t1',
          });
        }}
      />,
    );
    fireEvent.click(screen.getByTestId('resource-form-submit'));
    const banner = await screen.findByTestId('resource-form-error');
    expect(banner.getAttribute('data-kind')).toBe('forbidden');
    expect(banner.textContent).toContain('Access denied');
    expect(banner.textContent).toContain('Your permissions do not');
    expect(banner.textContent).not.toContain('/user/create');
  });

  it('a 503 DATABASE_BUSY: “database busy, try again in N s”, translated, as a warning', async () => {
    renderWithProviders(
      <ResourceForm
        mode="create"
        schema={schema}
        fields={fields}
        initialValues={{ name: 'ok', description: '' }}
        onCreate={async () => {
          throw new ApiError(503, { code: 'DATABASE_BUSY', message: 'database busy' }, undefined, 5);
        }}
      />,
    );
    fireEvent.click(screen.getByTestId('resource-form-submit'));
    const banner = await screen.findByTestId('resource-form-error');
    expect(banner.getAttribute('data-kind')).toBe('busy');
    expect(banner.textContent).toContain('Database momentarily busy');
    expect(banner.textContent).toContain('5 seconds');
    expect(banner.textContent).not.toContain('database busy');
  });

  it('surfaces the server field errors on the right field', async () => {
    renderWithProviders(
      <ResourceForm
        mode="create"
        schema={schema}
        fields={fields}
        initialValues={{ name: 'already-taken', description: '' }}
        onCreate={async () => {
          throw new ApiError(409, {
            code: 'project_already_exists',
            reason: 'Already taken.',
            errors: { name: 'Ce nom est déjà utilisé.' },
          });
        }}
      />,
    );
    fireEvent.click(screen.getByTestId('resource-form-submit'));
    expect(await screen.findByText('Ce nom est déjà utilisé.')).toBeTruthy();
  });

  it('a `secret` field is masked, without autofill, and its value goes in the body', async () => {
    const onCreate = vi.fn(async () => undefined);
    renderWithProviders(
      <ResourceForm
        mode="create"
        schema={schema}
        fields={[...fields, { name: 'value', kind: 'secret', label: 'Valeur', required: true }]}
        initialValues={{ name: 'PG_PASSWORD', description: '', value: '' }}
        onCreate={onCreate}
      />,
    );
    const input = document.getElementById('field-value') as HTMLInputElement;
    expect(input.type).toBe('password');
    expect(input.getAttribute('autocomplete')).toBe('new-password');
    expect(input.getAttribute('spellcheck')).toBe('false');
    fireEvent.change(input, { target: { value: 's3cr3t' } });
    // The entered value never appears as text in the document.
    expect(screen.queryByText('s3cr3t')).toBeNull();
    fireEvent.click(screen.getByTestId('resource-form-submit'));
    await waitFor(() => expect(onCreate).toHaveBeenCalledTimes(1));
    expect(onCreate).toHaveBeenCalledWith({ name: 'PG_PASSWORD', description: '', value: 's3cr3t' });
  });

  it('a `textfile` field: monospace, no spellcheck, and an imported file fills the field', async () => {
    const onCreate = vi.fn(async () => undefined);
    renderWithProviders(
      <ResourceForm
        mode="create"
        schema={schema}
        fields={[...fields, { name: 'kubeconfig', kind: 'textfile', label: 'Kubeconfig', accept: '.yaml' }]}
        initialValues={{ name: 'cluster', description: '', kubeconfig: '' }}
        onCreate={onCreate}
      />,
    );
    const area = document.getElementById('field-kubeconfig') as HTMLTextAreaElement;
    expect(area.className).toContain('font-mono');
    expect(area.getAttribute('spellcheck')).toBe('false');
    expect(area.getAttribute('autocomplete')).toBe('off');
    const picker = screen.getByTestId('field-kubeconfig-file') as HTMLInputElement;
    expect(picker.accept).toBe('.yaml');
    const file = new File(['apiVersion: v1\nkind: Config\n'], 'client.yaml', { type: 'text/yaml' });
    fireEvent.change(picker, { target: { files: [file] } });
    await waitFor(() => expect(area.value).toBe('apiVersion: v1\nkind: Config\n'));
    fireEvent.click(screen.getByTestId('resource-form-submit'));
    await waitFor(() => expect(onCreate).toHaveBeenCalledTimes(1));
    expect(onCreate).toHaveBeenCalledWith({
      name: 'cluster',
      description: '',
      kubeconfig: 'apiVersion: v1\nkind: Config\n',
    });
  });

  it('a file larger than 1 MiB is refused on import, the field stays empty', async () => {
    renderWithProviders(
      <ResourceForm
        mode="create"
        schema={schema}
        fields={[...fields, { name: 'kubeconfig', kind: 'textfile', label: 'Kubeconfig' }]}
        initialValues={{ name: 'cluster', description: '', kubeconfig: '' }}
        onCreate={vi.fn()}
      />,
    );
    const big = new File(['x'.repeat(1024 * 1024 + 1)], 'big.yaml');
    fireEvent.change(screen.getByTestId('field-kubeconfig-file'), { target: { files: [big] } });
    expect(await screen.findByText('File too large (1 MiB at most).')).toBeTruthy();
    expect((document.getElementById('field-kubeconfig') as HTMLTextAreaElement).value).toBe('');
  });

  it('the `message` of a `mapServerError` replaces the banner description', async () => {
    renderWithProviders(
      <ResourceForm
        mode="create"
        schema={schema}
        fields={fields}
        initialValues={{ name: 'cluster', description: '' }}
        onCreate={async () => {
          throw new ApiError(400, { code: 'KUBECONFIG_INSUFFICIENT_RIGHTS', message: 'lacks rights' });
        }}
        mapServerError={() => ({ message: 'Missing permissions: create pods.' })}
      />,
    );
    fireEvent.click(screen.getByTestId('resource-form-submit'));
    const banner = await screen.findByTestId('resource-form-error');
    expect(banner.textContent).toContain('Missing permissions: create pods.');
    expect(banner.textContent).not.toContain('lacks rights');
  });

  it('a `rows` field: rows with fixed columns, adding bounded by `max`, existing value kept', async () => {
    const onCreate = vi.fn(async () => undefined);
    renderWithProviders(
      <ResourceForm
        mode="create"
        schema={schema}
        fields={[
          ...fields,
          {
            name: 'bindings',
            kind: 'rows',
            label: 'Bindings',
            max: 2,
            columns: [
              {
                name: 'connection_id',
                label: 'Connection',
                kind: 'select',
                options: [{ value: 'cnx_a', label: 'pg-a' }],
              },
              { name: 'prefix', label: 'Prefix', kind: 'text', mono: true },
            ],
          },
        ]}
        initialValues={{
          name: 'job',
          description: '',
          bindings: [{ connection_id: 'cnx_retiree', prefix: 'OLD' }],
        }}
        onCreate={onCreate}
      />,
    );
    const group = screen.getByRole('group', { name: 'Bindings' });
    // The connection absent from the catalog stays selected, under its value.
    expect(group.textContent).toContain('cnx_retiree');
    fireEvent.click(screen.getByTestId('rows-bindings-add'));
    const prefix = screen.getByLabelText('Prefix, row 2') as HTMLInputElement;
    expect(prefix.className).toContain('font-mono');
    fireEvent.change(prefix, { target: { value: 'NEW' } });
    // Two rows: `max` reached, no more adding.
    expect((screen.getByTestId('rows-bindings-add') as HTMLButtonElement).disabled).toBe(true);
    fireEvent.click(screen.getByRole('button', { name: 'Remove row 1' }));
    expect((screen.getByTestId('rows-bindings-add') as HTMLButtonElement).disabled).toBe(false);
    fireEvent.click(screen.getByTestId('resource-form-submit'));
    await waitFor(() => expect(onCreate).toHaveBeenCalledTimes(1));
    expect(onCreate).toHaveBeenCalledWith({
      name: 'job',
      description: '',
      bindings: [{ connection_id: '', prefix: 'NEW' }],
    });
  });
});

describe('ResourceForm — a form that can only be refused', () => {
  it('disables the button, writes why next to it, and sends nothing', () => {
    const onCreate = vi.fn();
    renderWithProviders(
      <ResourceForm
        mode="create"
        schema={schema}
        fields={fields}
        initialValues={{ name: 'conso', description: '' }}
        blocked={(values) => (values['name'] === 'conso' ? 'The driver is missing.' : undefined)}
        onCreate={onCreate}
      />,
    );
    const button = screen.getByTestId('resource-form-submit');
    expect(button).toHaveProperty('disabled', true);
    expect(button.getAttribute('aria-describedby')).toBe('resource-form-blocked');
    expect(screen.getByRole('status').textContent).toBe('The driver is missing.');
    // Enter in a field submits the form without the button.
    fireEvent.submit(screen.getByTestId('resource-form'));
    expect(onCreate).not.toHaveBeenCalled();
    fireEvent.change(screen.getByLabelText(/Nom/u), { target: { value: 'ventes' } });
    expect(button).toHaveProperty('disabled', false);
  });
});
