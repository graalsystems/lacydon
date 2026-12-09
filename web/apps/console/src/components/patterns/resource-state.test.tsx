// SPDX-License-Identifier: Apache-2.0
import { ApiError } from '@graal/api';
import { fireEvent, screen, waitFor } from '@testing-library/react';
import { beforeAll, describe, expect, it, vi } from 'vitest';
import i18n from '@/i18n';
import { renderWithProviders } from '@/test/render';
import { ResourceState } from './resource-state';

const TRACE = '4bf92f3577b34da6a3ce929d0e0e4736';

describe('ResourceState — référence de corrélation', () => {
  beforeAll(() => i18n.changeLanguage('fr'));

  it('une erreur 5xx avec traceId affiche « Référence : » et ses 8 premiers caractères, copie la valeur entière', async () => {
    const writeText = vi.fn(() => Promise.resolve());
    Object.defineProperty(navigator, 'clipboard', { value: { writeText }, configurable: true });
    renderWithProviders(<ResourceState kind="error" error={new ApiError(500, { traceId: TRACE })} />);
    const reference = screen.getByTestId('problem-reference');
    expect(reference.textContent).toContain('Référence :4bf92f35');
    expect(reference.textContent).not.toContain(TRACE);
    fireEvent.click(screen.getByRole('button', { name: 'Copier la référence de l’erreur' }));
    await waitFor(() => expect(writeText).toHaveBeenCalledWith(TRACE));
  });

  it('rien sans référence : erreur sans traceId, 4xx, 501, ou état sans erreur', () => {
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
