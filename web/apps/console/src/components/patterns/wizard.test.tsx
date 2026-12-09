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
  it('refuse de passer à l’étape suivante tant que l’étape courante est invalide', () => {
    wizard();
    fireEvent.click(screen.getByTestId('wizard-next'));
    expect(screen.getByTestId('wizard').getAttribute('data-step')).toBe('basics');
  });

  it('ne perd rien au retour en arrière', () => {
    wizard();
    fireEvent.change(screen.getByLabelText(/Nom/), { target: { value: 'conso' } });
    fireEvent.click(screen.getByTestId('wizard-next'));
    expect(screen.getByTestId('wizard').getAttribute('data-step')).toBe('schedule');
    fireEvent.click(screen.getByTestId('wizard-previous'));
    expect((screen.getByLabelText(/Nom/) as HTMLInputElement).value).toBe('conso');
  });

  it('valide le cron de l’étape 2 avant d’appeler onSubmit', async () => {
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

  it('ramène à la première étape fautive lors de la validation finale', () => {
    wizard();
    fireEvent.change(screen.getByLabelText(/Nom/), { target: { value: 'conso' } });
    fireEvent.click(screen.getByTestId('wizard-next'));
    fireEvent.change(screen.getByLabelText(/Cron/), { target: { value: '0 6 * * *' } });
    // L'étape 1 est vidée après coup : la validation finale doit y revenir.
    fireEvent.click(screen.getByTestId('wizard-previous'));
    fireEvent.change(screen.getByLabelText(/Nom/), { target: { value: '' } });
    fireEvent.click(screen.getByTestId('wizard-next'));
    expect(screen.getByTestId('wizard').getAttribute('data-step')).toBe('basics');
  });
});
