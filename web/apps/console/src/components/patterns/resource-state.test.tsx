// SPDX-License-Identifier: Apache-2.0
import { ApiError } from '@graal/api';
import { fireEvent, screen, waitFor } from '@testing-library/react';
import { beforeAll, describe, expect, it, vi } from 'vitest';
import i18n from '@/i18n';
import { renderWithProviders } from '@/test/render';
import { errorDetail, problemDescription } from './errors';
import { ResourceState } from './resource-state';

const TRACE = '4bf92f3577b34da6a3ce929d0e0e4736';

describe('ResourceState — correlation reference', () => {
  beforeAll(() => i18n.changeLanguage('fr'));

  it('a 5xx error with traceId shows “Référence :” and its first 8 characters, copies the whole value', async () => {
    const writeText = vi.fn(() => Promise.resolve());
    Object.defineProperty(navigator, 'clipboard', { value: { writeText }, configurable: true });
    renderWithProviders(<ResourceState kind="error" error={new ApiError(500, { traceId: TRACE })} />);
    const reference = screen.getByTestId('problem-reference');
    expect(reference.textContent).toContain('Référence :4bf92f35');
    expect(reference.textContent).not.toContain(TRACE);
    fireEvent.click(screen.getByRole('button', { name: 'Copier la référence de l’erreur' }));
    await waitFor(() => expect(writeText).toHaveBeenCalledWith(TRACE));
  });

  it('nothing without a reference: error without traceId, 4xx, 501, or state without error', () => {
    const { rerender } = renderWithProviders(<ResourceState kind="error" error={new ApiError(500, {})} />);
    expect(screen.queryByTestId('problem-reference')).toBeNull();
    rerender(<ResourceState kind="not-found" error={new ApiError(404, { traceId: TRACE })} />);
    expect(screen.queryByTestId('problem-reference')).toBeNull();
    rerender(
      <ResourceState
        kind="unavailable"
        error={new ApiError(501, { code: 'feature_disabled', traceId: TRACE })}
      />,
    );
    expect(screen.queryByTestId('problem-reference')).toBeNull();
    rerender(<ResourceState kind="error" />);
    expect(screen.queryByTestId('problem-reference')).toBeNull();
  });
});

describe('ResourceState — a missing database driver', () => {
  beforeAll(() => i18n.changeLanguage('fr'));

  const error = new ApiError(501, {
    code: 'feature_disabled',
    message: "The feature 'datawarehouse.driver.db2' is not enabled on this installation.",
  });

  it('names the database and who can add the driver, in the language of the person', () => {
    renderWithProviders(<ResourceState kind="unavailable" detail={errorDetail(error)} error={error} />);
    const state = screen.getByTestId('resource-state-unavailable');
    expect(state.textContent).toContain('Le pilote IBM DB2 n’est pas installé.');
    expect(state.textContent).toContain('La personne qui exploite la plateforme peut l’ajouter.');
    expect(state.textContent).not.toContain('datawarehouse.driver');
  });

  it('the same sentence in a form, a wizard or a toast', () => {
    expect(problemDescription(i18n.t, 'unavailable', error)).toMatch(/^Le pilote IBM DB2/u);
    const other = new ApiError(501, {
      code: 'feature_disabled',
      message: 'feature_disabled: datawarehouse.trino',
    });
    expect(problemDescription(i18n.t, 'unavailable', other)).toBe('feature_disabled: datawarehouse.trino');
  });
});
