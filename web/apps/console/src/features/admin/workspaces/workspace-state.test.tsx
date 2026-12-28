// SPDX-License-Identifier: Apache-2.0
import { screen } from '@testing-library/react';
import { describe, expect, it } from 'vitest';
import i18n from '@/i18n';
import { WarehouseStatusBadge } from '@/features/data/warehouses/warehouse-status';
import { renderWithProviders } from '@/test/render';
import { ResourceStatusBadge } from '../shared/status';
import { OpenWorkspace } from './workspace-pages';

describe('a state that the API could not read', () => {
  // The API answers `unknown`: neither the word itself in a French page, nor “stopped”.
  it.each([
    ['en', 'Unknown'],
    ['fr', 'Inconnu'],
  ])('has its word in the badges and on the button that opens a workspace (%s)', async (lng, word) => {
    const before = i18n.language;
    await i18n.changeLanguage(lng);
    try {
      renderWithProviders(
        <>
          <ResourceStatusBadge status="unknown" />
          <WarehouseStatusBadge status="unknown" />
          <OpenWorkspace workspace={{ id: 'ws-1', name: 'forecasts', type: 'jupyter', status: 'unknown' }} />
        </>,
      );
      expect(screen.getAllByText(word)).toHaveLength(3);
      expect(screen.getByRole('button', { name: word }).hasAttribute('disabled')).toBe(true);
    } finally {
      await i18n.changeLanguage(before);
    }
  });

  it('a state the console does not know is still shown as it came', () => {
    renderWithProviders(
      <>
        <ResourceStatusBadge status="hibernating" />
        <WarehouseStatusBadge status="hibernating" />
      </>,
    );
    expect(screen.getAllByText('hibernating')).toHaveLength(2);
  });
});
