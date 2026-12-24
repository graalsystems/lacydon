// SPDX-License-Identifier: Apache-2.0
import { expect, test, type Browser } from '@playwright/test';

/**
 * The console speaks English unless the browser asks for French, or the person chose a language here.
 * The other specs run in fr-FR (playwright.config.ts): this is the only one that sees the default.
 */
async function open(browser: Browser, locale: string, stored?: string) {
  const context = await browser.newContext({ locale });
  if (stored) await context.addInitScript((lang) => localStorage.setItem('graal.lang', lang), stored);
  const page = await context.newPage();
  await page.goto('/login');
  return { context, html: page.locator('html') };
}

for (const { locale, stored, expected } of [
  { locale: 'en-US', expected: /^en/ },
  { locale: 'de-DE', expected: /^en/ },
  { locale: 'fr-FR', expected: /^fr/ },
  { locale: 'fr-CA', expected: /^fr/ },
  { locale: 'fr-FR', stored: 'en', expected: /^en/ },
  { locale: 'de-DE', stored: 'fr', expected: /^fr/ },
]) {
  test(`browser in ${locale}${stored ? `, choice "${stored}"` : ''}`, async ({ browser }) => {
    const { context, html } = await open(browser, locale, stored);
    const french = String(expected).includes('fr');
    await expect(html).toHaveAttribute('lang', expected);
    await expect(html).toContainText(french ? /connexion|connecter/i : /sign in/i);
    await expect(html).not.toContainText(french ? /sign in/i : /connexion|connecter/i);
    await context.close();
  });
}
