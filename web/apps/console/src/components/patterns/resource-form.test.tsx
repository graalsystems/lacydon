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

const original = { id: 'job_1', name: 'conso', description: 'avant', timeout_seconds: 3600 };

describe('ResourceForm', () => {
  it('bloque l’envoi et montre l’erreur de champ quand le schéma refuse', async () => {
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

  it('en édition, n’émet AUCUNE requête quand rien n’a changé', async () => {
    const onPatch = vi.fn(async () => undefined);
    renderWithProviders(
      <ResourceForm
        mode="edit"
        original={original}
        schema={schema}
        fields={fields}
        initialValues={{ name: 'conso', description: 'avant' }}
        toPayload={(values) => ({ ...original, name: values['name'], description: values['description'] })}
        onPatch={onPatch}
      />,
    );
    fireEvent.click(screen.getByTestId('resource-form-submit'));
    await waitFor(() => expect(screen.getByTestId('resource-form')).toBeTruthy());
    expect(onPatch).not.toHaveBeenCalled();
  });

  it('en édition, émet un JSON Patch RFC 6902 minimal', async () => {
    let captured: JsonPatchOperation[] = [];
    renderWithProviders(
      <ResourceForm
        mode="edit"
        original={original}
        schema={schema}
        fields={fields}
        initialValues={{ name: 'conso', description: 'avant' }}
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

  it('affiche un 501 feature_disabled en ton neutre, pas en erreur rouge', async () => {
    renderWithProviders(
      <ResourceForm
        mode="create"
        schema={schema}
        fields={fields}
        initialValues={{ name: 'ok', description: '' }}
        onCreate={async () => {
          throw new ApiError(501, { code: 'feature_disabled', reason: 'Coupée.' });
        }}
      />,
    );
    fireEvent.click(screen.getByTestId('resource-form-submit'));
    const banner = await screen.findByTestId('resource-form-error');
    expect(banner.getAttribute('data-kind')).toBe('unavailable');
    expect(banner.textContent).toContain('Coupée.');
  });

  it('un 403 est dit par le texte traduit, sans le message brut du contrat', async () => {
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

  it('un 503 DATABASE_BUSY : « base occupée, réessayez dans N s », traduit, en avertissement', async () => {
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

  it('remonte les erreurs de champ du serveur sur le bon champ', async () => {
    renderWithProviders(
      <ResourceForm
        mode="create"
        schema={schema}
        fields={fields}
        initialValues={{ name: 'deja-pris', description: '' }}
        onCreate={async () => {
          throw new ApiError(409, {
            code: 'project_already_exists',
            reason: 'Déjà pris.',
            errors: { name: 'Ce nom est déjà utilisé.' },
          });
        }}
      />,
    );
    fireEvent.click(screen.getByTestId('resource-form-submit'));
    expect(await screen.findByText('Ce nom est déjà utilisé.')).toBeTruthy();
  });

  it('un champ `secret` est masqué, sans saisie automatique, et sa valeur part dans le corps', async () => {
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
    // La valeur saisie n'apparaît jamais comme texte dans le document.
    expect(screen.queryByText('s3cr3t')).toBeNull();
    fireEvent.click(screen.getByTestId('resource-form-submit'));
    await waitFor(() => expect(onCreate).toHaveBeenCalledTimes(1));
    expect(onCreate).toHaveBeenCalledWith({ name: 'PG_PASSWORD', description: '', value: 's3cr3t' });
  });

  it('un champ `textfile` : chasse fixe, sans correcteur, et un fichier importé remplit le champ', async () => {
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

  it('un fichier de plus de 1 Mio est refusé à l’import, le champ reste vide', async () => {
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

  it('le `message` d’un `mapServerError` remplace la description du bandeau', async () => {
    renderWithProviders(
      <ResourceForm
        mode="create"
        schema={schema}
        fields={fields}
        initialValues={{ name: 'cluster', description: '' }}
        onCreate={async () => {
          throw new ApiError(400, { code: 'KUBECONFIG_INSUFFICIENT_RIGHTS', message: 'lacks rights' });
        }}
        mapServerError={() => ({ message: 'Droits manquants : create pods.' })}
      />,
    );
    fireEvent.click(screen.getByTestId('resource-form-submit'));
    const banner = await screen.findByTestId('resource-form-error');
    expect(banner.textContent).toContain('Droits manquants : create pods.');
    expect(banner.textContent).not.toContain('lacks rights');
  });

  it('un champ `rows` : lignes à colonnes fixes, ajout borné par `max`, valeur en place gardée', async () => {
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
    // La connexion absente du catalogue reste choisie, sous sa valeur.
    expect(group.textContent).toContain('cnx_retiree');
    fireEvent.click(screen.getByTestId('rows-bindings-add'));
    const prefix = screen.getByLabelText('Prefix, row 2') as HTMLInputElement;
    expect(prefix.className).toContain('font-mono');
    fireEvent.change(prefix, { target: { value: 'NEW' } });
    // Deux lignes : `max` atteint, plus d'ajout.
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
