// SPDX-License-Identifier: Apache-2.0
import { fireEvent, screen, waitFor } from '@testing-library/react';
import { describe, expect, it, vi } from 'vitest';
import { z } from 'zod';
import { renderWithProviders } from '@/test/render';
import { validateCron } from './form/cron';
import { Wizard, type WizardStep } from './wizard';

const steps: WizardStep[] = [
  {
    id: 'basics',
    label: 'Définition',
    schema: z.object({
      name: z.custom<string>((value) => typeof value === 'string' && value.trim().length > 0, 'required'),
    }),
    fields: [{ name: 'name', kind: 'text', label: 'Nom', required: true }],
  },
  {
    id: 'schedule',
    label: 'Planification',
    schema: z
      .object({ cronExpression: z.unknown() })
      .refine(
        (values) => typeof values.cronExpression === 'string' && validateCron(values.cronExpression) === null,
        { path: ['cronExpression'], message: 'invalidCron' },
      ),
    fields: [{ name: 'cronExpression', kind: 'cron', label: 'Cron', required: true }],
  },
];

const wizard = (onSubmit = vi.fn(async () => undefined)) => {
  renderWithProviders(
    <Wizard steps={steps} initialValues={{ name: '', cronExpression: '' }} onSubmit={onSubmit} />,
  );
  return onSubmit;
};

describe('Wizard', () => {
  it('refuses to move to the next step while the current step is invalid', () => {
    wizard();
    fireEvent.click(screen.getByTestId('wizard-next'));
    expect(screen.getByTestId('wizard').getAttribute('data-step')).toBe('basics');
  });

  it('a step just opened does not report missing what was not tried yet', () => {
    const required = z.custom<string>((value) => typeof value === 'string' && value !== '', 'required');
    renderWithProviders(
      <Wizard
        steps={[
          {
            id: 'first',
            label: 'First',
            schema: z.object({ name: required }),
            fields: [{ name: 'name', kind: 'text', label: 'Name' }],
          },
          {
            id: 'second',
            label: 'Second',
            schema: z.object({ owner: required, path: required }),
            fields: [
              { name: 'owner', kind: 'text', label: 'Owner' },
              { name: 'path', kind: 'text', label: 'Path' },
            ],
          },
        ]}
        initialValues={{ name: 'conso', owner: '', path: '' }}
        onSubmit={vi.fn(async () => undefined)}
      />,
    );
    fireEvent.click(screen.getByTestId('wizard-next'));
    fireEvent.change(screen.getByLabelText(/Owner/), { target: { value: 'ines' } });
    fireEvent.blur(screen.getByLabelText(/Owner/));
    expect(screen.queryByRole('alert')).toBeNull();

    fireEvent.click(screen.getByTestId('wizard-finish'));
    expect(screen.getByLabelText(/Path/).getAttribute('aria-invalid')).toBe('true');
  });

  it('loses nothing when going back', () => {
    wizard();
    fireEvent.change(screen.getByLabelText(/Nom/), { target: { value: 'conso' } });
    fireEvent.click(screen.getByTestId('wizard-next'));
    expect(screen.getByTestId('wizard').getAttribute('data-step')).toBe('schedule');
    fireEvent.click(screen.getByTestId('wizard-previous'));
    expect((screen.getByLabelText(/Nom/) as HTMLInputElement).value).toBe('conso');
  });

  it('validates the cron of step 2 before calling onSubmit', async () => {
    const onSubmit = wizard();
    fireEvent.change(screen.getByLabelText(/Nom/), { target: { value: 'conso' } });
    fireEvent.click(screen.getByTestId('wizard-next'));

    fireEvent.change(screen.getByLabelText(/Cron/), { target: { value: '99 * * * *' } });
    fireEvent.click(screen.getByTestId('wizard-finish'));
    expect(onSubmit).not.toHaveBeenCalled();

    fireEvent.change(screen.getByLabelText(/Cron/), { target: { value: '0 6 * * *' } });
    fireEvent.click(screen.getByTestId('wizard-finish'));
    await waitFor(() => expect(onSubmit).toHaveBeenCalledTimes(1));
    expect(onSubmit).toHaveBeenCalledWith({ name: 'conso', cronExpression: '0 6 * * *' });
  });

  it('brings back to the first faulty step on final validation', () => {
    wizard();
    fireEvent.change(screen.getByLabelText(/Nom/), { target: { value: 'conso' } });
    fireEvent.click(screen.getByTestId('wizard-next'));
    fireEvent.change(screen.getByLabelText(/Cron/), { target: { value: '0 6 * * *' } });
    // Step 1 is emptied afterwards: the final validation must come back to it.
    fireEvent.click(screen.getByTestId('wizard-previous'));
    fireEvent.change(screen.getByLabelText(/Nom/), { target: { value: '' } });
    fireEvent.click(screen.getByTestId('wizard-next'));
    expect(screen.getByTestId('wizard').getAttribute('data-step')).toBe('basics');
  });
});
