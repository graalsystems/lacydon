// SPDX-License-Identifier: Apache-2.0
import { ApiError } from '@graal/api';
import type * as Router from '@tanstack/react-router';
import { fireEvent, screen, waitFor, within } from '@testing-library/react';
import { beforeEach, describe, expect, it, vi } from 'vitest';
import i18n from '@/i18n';
import { renderWithProviders } from '@/test/render';
import { DeleteAction } from './delete-action';

const toastError = vi.fn();
vi.mock('sonner', () => ({ toast: { error: (message: string) => toastError(message), success: vi.fn() } }));
vi.mock('@tanstack/react-router', async (original) => ({
  ...(await original<typeof Router>()),
  useNavigate: () => vi.fn(),
}));

function renderDelete(remove: () => Promise<unknown>) {
  renderWithProviders(
    <DeleteAction
      label="Supprimer"
      confirm="Supprimer ce jeton ?"
      deleted="Supprimé."
      remove={remove}
      invalidate={[]}
      backTo="/t1/tokens"
      testId="token-delete"
    />,
  );
  fireEvent.click(screen.getByTestId('token-delete'));
  fireEvent.click(
    within(screen.getByTestId('token-delete-dialog')).getByRole('button', { name: 'Supprimer' }),
  );
}

beforeEach(() => toastError.mockReset());

describe('DeleteAction — un refus de droit', () => {
  it('un 403 donne le toast traduit, pas le message brut du contrat', async () => {
    renderDelete(async () => {
      throw new ApiError(403, {
        code: 'UNAUTHORIZED',
        message: 'You need at one of the following action: /user/delete',
      });
    });
    await waitFor(() => expect(toastError).toHaveBeenCalledTimes(1));
    expect(toastError.mock.calls[0]?.[0]).toContain('Deletion refused');
    expect(toastError.mock.calls[0]?.[0]).not.toContain('/user/delete');
  });

  it('un 503 donne « réessayez », pas un échec définitif', async () => {
    renderDelete(async () => {
      throw new ApiError(503, { code: 'DATABASE_BUSY' }, undefined, 3);
    });
    await waitFor(() => expect(toastError).toHaveBeenCalledTimes(1));
    expect(toastError.mock.calls[0]?.[0]).toContain('3 seconds');
  });

  it('un 409 `GROUP_MANAGED_BY_SCIM` (ADR 0121) est dit en clair, pas en anglais du backend', async () => {
    renderDelete(async () => {
      throw new ApiError(409, {
        code: 'GROUP_MANAGED_BY_SCIM',
        message: 'Group grp_x is managed by the directory of the tenant (SCIM): change it there',
      });
    });
    await waitFor(() => expect(toastError).toHaveBeenCalledTimes(1));
    expect(toastError.mock.calls[0]?.[0]).toBe(i18n.t('access.scim.group.managed'));
  });

  it('une autre erreur garde la raison du contrat', async () => {
    renderDelete(async () => {
      throw new ApiError(409, { code: 'conflict', reason: 'Jeton encore utilisé.' });
    });
    await waitFor(() => expect(toastError).toHaveBeenCalledTimes(1));
    expect(toastError.mock.calls[0]?.[0]).toContain('Jeton encore utilisé.');
  });
});
