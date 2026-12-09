// SPDX-License-Identifier: Apache-2.0
import { fireEvent, screen } from '@testing-library/react';
import { afterEach, beforeAll, describe, expect, it } from 'vitest';
import i18n from '@/i18n';
import { renderWithProviders } from '@/test/render';
import { ThemeProvider } from '@/theme/theme-provider';
import { PreferencesPage } from './preferences-page';

describe('préférences', () => {
  beforeAll(() => i18n.changeLanguage('fr'));
  afterEach(async () => {
    localStorage.clear();
    await i18n.changeLanguage('fr');
  });

  it('le mode choisi s’applique à <html> et se garde dans ce navigateur', () => {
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

  it('la langue change l’interface aussitôt', async () => {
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
