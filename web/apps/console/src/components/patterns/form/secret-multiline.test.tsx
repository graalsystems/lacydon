// SPDX-License-Identifier: Apache-2.0
import { fireEvent, screen, waitFor } from '@testing-library/react';
import { describe, expect, it, vi } from 'vitest';
import { z } from 'zod';
import { ResourceForm } from '@/components/patterns/resource-form';
import { renderWithProviders } from '@/test/render';
import { TEXTFILE_MAX_BYTES, type FieldSpec } from './field-spec';

/** Not a key: the shape of one, built from pieces. */
const LINES = [
  ['-----BEGIN', 'PRIVATE KEY-----'].join(' '),
  'xxxxxxxx',
  'xxxxxxxx',
  ['-----END', 'PRIVATE KEY-----'].join(' '),
];
const PEM = `${LINES.join('\n')}\n`;

const schema = z.object({ key: z.custom((value) => value !== '', 'required') });

function mount(multiline = true) {
  const onCreate = vi.fn((_: unknown) => Promise.resolve());
  const field: FieldSpec = {
    name: 'key',
    kind: 'secret',
    label: 'Key',
    description: 'The key of the account.',
    required: true,
    ...(multiline ? { multiline: true } : {}),
  };
  const view = renderWithProviders(
    <ResourceForm
      mode="create"
      schema={schema}
      fields={[field]}
      initialValues={{ key: '' }}
      onCreate={onCreate}
    />,
  );
  return { ...view, onCreate };
}

const control = () => screen.getByLabelText(/^Key/u) as HTMLInputElement | HTMLTextAreaElement;

const description = () =>
  (control().getAttribute('aria-describedby') ?? '')
    .split(' ')
    .map((id) => document.getElementById(id)?.textContent)
    .join(' ');

/** `false` when the field took the text itself; `true` leaves it to the browser. */
const paste = (text: string) => fireEvent.paste(control(), { clipboardData: { getData: () => text } });

async function sent(onCreate: ReturnType<typeof mount>['onCreate']) {
  fireEvent.click(screen.getByTestId('resource-form-submit'));
  await waitFor(() => expect(onCreate).toHaveBeenCalled());
  return (onCreate.mock.calls[0]?.[0] as { key: string }).key;
}

/** Everything the page holds apart from the value property of the controls. */
const clearText = () => document.body.innerHTML;

describe('secret field of several lines', () => {
  it('starts as a masked single line, without autofill or spell check', () => {
    mount();
    expect(control().tagName).toBe('INPUT');
    expect(control()).toHaveProperty('type', 'password');
    expect(control().getAttribute('autocomplete')).toBe('new-password');
    expect(control().getAttribute('spellcheck')).toBe('false');
  });

  it('keeps every line of a pasted key, its final line break too', async () => {
    const { onCreate } = mount();
    control().focus();
    paste(PEM.replaceAll('\n', '\r\n'));
    const area = control();
    expect(area.tagName).toBe('TEXTAREA');
    expect(document.activeElement).toBe(area);
    expect(area.value).toBe(PEM);
    expect(area.className).toContain('[-webkit-text-security:disc]');
    expect(fireEvent.copy(area)).toBe(false);
    expect(fireEvent.cut(area)).toBe(false);
    expect(area.getAttribute('autocomplete')).toBe('off');
    expect(area.getAttribute('spellcheck')).toBe('false');
    expect(screen.getByText('4 lines')).toBeTruthy();
    expect(clearText()).not.toContain('xxxxxxxx');
    expect(clearText()).not.toContain('PRIVATE KEY');
    expect(await sent(onCreate)).toBe(PEM);
  });

  it('takes a password copied with its line break as one line', async () => {
    const { onCreate } = mount();
    paste('dummy-value\r\n');
    expect(control().tagName).toBe('INPUT');
    expect(control().value).toBe('dummy-value');
    expect(clearText()).not.toContain('dummy-value');
    expect(await sent(onCreate)).toBe('dummy-value');
  });

  it.each([
    ['base64', 76, 'x'.repeat(170) + '=='],
    ['openssl', 64, 'x'.repeat(128)],
    ['xxd', 60, 'f'.repeat(64)],
  ])('takes a value that %s cut in lines as the one line it is', async (_, width, whole) => {
    const { onCreate } = mount();
    paste(`${whole.match(new RegExp(`.{1,${width}}`, 'gu'))?.join('\n')}\n`);
    expect(control().tagName).toBe('INPUT');
    expect(await sent(onCreate)).toBe(whole);
  });

  it.each([
    ['short lines', 'xxxxxxxx\nxxxxxxxx'],
    ['lines of unequal width', `${'x'.repeat(76)}\n${'x'.repeat(70)}\nxx`],
    ['a last line longer than the others', `${'x'.repeat(64)}\n${'x'.repeat(70)}`],
    ['words', `${'word '.repeat(13)}\nend`],
  ])('keeps the line breaks of %s', async (_, several) => {
    const { onCreate } = mount();
    paste(several);
    expect(control().tagName).toBe('TEXTAREA');
    expect(await sent(onCreate)).toBe(several);
  });

  it('leaves a paste without line break, and typing, to the browser', async () => {
    const { onCreate } = mount();
    expect(paste('dummy')).toBe(true);
    fireEvent.change(control(), { target: { value: 'dummy-typed' } });
    expect(control().tagName).toBe('INPUT');
    expect(await sent(onCreate)).toBe('dummy-typed');
  });

  it('returns to a single line once emptied, with the focus', () => {
    mount();
    control().focus();
    paste(PEM);
    fireEvent.change(control(), { target: { value: 'xxxxxxxx' } });
    expect(control().tagName).toBe('TEXTAREA');
    expect(screen.getByText('1 line')).toBeTruthy();
    fireEvent.change(control(), { target: { value: '' } });
    expect(control().tagName).toBe('INPUT');
    expect(document.activeElement).toBe(control());
    expect(control().value).toBe('');
  });

  it('keeps its name, description and error through both shapes', async () => {
    mount();
    expect(description()).toBe('The key of the account.');
    paste(PEM);
    expect(control().labels?.[0]?.textContent).toMatch(/^Key/u);
    expect(description()).toBe('The key of the account. 4 lines');
    fireEvent.change(control(), { target: { value: '' } });
    fireEvent.click(screen.getByTestId('resource-form-submit'));
    await screen.findByRole('alert');
    expect(control().getAttribute('aria-invalid')).toBe('true');
    expect(description()).toBe('This field is required.');
  });

  it('imports a file without showing it', async () => {
    const { onCreate } = mount();
    const file = new File([PEM.replaceAll('\n', '\r\n')], 'key.pem');
    fireEvent.change(screen.getByTestId('field-key-file'), { target: { files: [file] } });
    await waitFor(() => expect(control().tagName).toBe('TEXTAREA'));
    expect(clearText()).not.toContain('xxxxxxxx');
    expect(await sent(onCreate)).toBe(PEM);
  });

  it('refuses a file too large', async () => {
    mount();
    const file = new File(['x'.repeat(TEXTFILE_MAX_BYTES + 1)], 'big.pem');
    fireEvent.change(screen.getByTestId('field-key-file'), { target: { files: [file] } });
    expect((await screen.findByRole('alert')).textContent).toContain('File too large');
    expect(control().value).toBe('');
  });

  it('changes nothing to a field that does not ask for it', () => {
    mount(false);
    expect(paste(PEM)).toBe(true);
    expect(control().tagName).toBe('INPUT');
    expect(screen.queryByTestId('field-key-import')).toBeNull();
  });
});
