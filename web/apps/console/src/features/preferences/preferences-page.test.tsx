// SPDX-License-Identifier: Apache-2.0
import { fireEvent, screen } from '@testing-library/react';
import { afterEach, beforeAll, describe, expect, it } from 'vitest';
import i18n from '@/i18n';
import { renderWithProviders } from '@/test/render';
import { ThemeProvider } from '@/theme/theme-provider';
import { PreferencesPage } from './preferences-page';

describe('preferences', () => {
  beforeAll(() => i18n.changeLanguage('fr'));
  afterEach(async () => {
    localStorage.clear();
    await i18n.changeLanguage('fr');
  });

  it('the chosen mode applies to <html> and is kept in this browser', () => {
    renderWithProviders(
      <ThemeProvider>
        <PreferencesPage />
      </ThemeProvider>,
    );
    fireEvent.click(screen.getByTestId('preferences-theme-light'));
    expect(document.documentElement.dataset['mode']).toBe('light');
    expect(JSON.parse(localStorage.getItem('graal.theme') ?? '{}')).toMatchObject({ mode: 'light' });
    expect(screen.getByTestId('preferences-theme-light').getAttribute('data-state')).toBe('on');
  });

  it('the language changes the interface at once', async () => {
    renderWithProviders(
      <ThemeProvider>
        <PreferencesPage />
      </ThemeProvider>,
    );
    expect(screen.getByRole('heading', { name: 'Préférences' })).toBeTruthy();
    fireEvent.click(screen.getByTestId('preferences-language-en'));
    expect(await screen.findByRole('heading', { name: 'Preferences' })).toBeTruthy();
  });
});
