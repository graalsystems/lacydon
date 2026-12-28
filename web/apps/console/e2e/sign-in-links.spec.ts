// SPDX-License-Identifier: Apache-2.0
import { expect, test, type Page } from '@playwright/test';

/**
 * A link opened without a session goes through /login: the console must come back to the whole address,
 * path, query and hash, and the page must show what the link was sent for.
 */
const TENANT = 'energie-demo';
const GLOSSARY = `/${TENANT}/glossary`;

async function signIn(page: Page, organization = TENANT) {
  await page.getByLabel('Organisation').fill(organization);
  await page.getByRole('button', { name: 'Continuer' }).click();
  await expect(page.getByRole('navigation', { name: 'Navigation principale' })).toBeVisible();
}

const address = (page: Page) => {
  const url = new URL(page.url());
  return `${url.pathname}${url.search}${url.hash}`;
};

test('a deep link opened without a session: query and hash are kept, the page shows the search', async ({
  page,
}) => {
  await page.goto(`${GLOSSARY}?search=livraison#terms`);
  await page.waitForURL((url) => url.pathname === '/login');
  await signIn(page);
  await expect.poll(() => address(page)).toBe(`${GLOSSARY}?search=livraison#terms`);
  await expect(page.getByTestId('glossary-search-input')).toHaveValue('livraison');
  await expect(page.getByTestId('glossary-list')).toContainText('Point de livraison');
  await expect(page.getByTestId('glossary-list')).not.toContainText('Consommation');
});

test('a search made of digits stays a text through the sign-in', async ({ page }) => {
  const link = `${GLOSSARY}?search=%222024%22`;
  await page.goto(link);
  await page.waitForURL((url) => url.pathname === '/login');
  await signIn(page);
  await expect.poll(() => address(page)).toBe(link);
  await expect(page.getByTestId('glossary-search-input')).toHaveValue('2024');
});

test('a search somebody types in the address, digits without quotes: the page searches it', async ({
  page,
}) => {
  await page.goto(`${GLOSSARY}?search=2024`);
  await page.waitForURL((url) => url.pathname === '/login');
  await signIn(page);
  await expect(page.getByTestId('glossary-search-input')).toHaveValue('2024');
});

test('a version typed in the address keeps its last zero', async ({ page }) => {
  await page.goto(`${GLOSSARY}?search=1.10`);
  await page.waitForURL((url) => url.pathname === '/login');
  await signIn(page);
  await expect(page.getByTestId('glossary-search-input')).toHaveValue('1.10');
});

test('a link to a tab that is gone opens the page on its first tab', async ({ page }) => {
  await page.goto(`/${TENANT}/me?tab=gone`);
  await page.waitForURL((url) => url.pathname === '/login');
  await signIn(page);
  await expect(page.getByRole('tab').first()).toHaveAttribute('aria-selected', 'true');
  await expect(page.getByTestId('profile-feed')).toBeVisible();
});

for (const target of [
  '//evil.example/x',
  '/\\evil.example/x',
  'https://evil.example/x',
  'javascript:alert(1)',
  '/login',
  '/callback',
]) {
  test(`returnTo=${target} opens the overview of the organization`, async ({ page }) => {
    const outside: string[] = [];
    page.on('request', (request) => {
      if (new URL(request.url()).hostname === 'evil.example') outside.push(request.url());
    });
    await page.goto(`/login?returnTo=${encodeURIComponent(target)}`);
    await signIn(page);
    await page.waitForURL((url) => url.pathname.startsWith(`/${TENANT}/`));
    expect(new URL(page.url()).hostname).toBe('127.0.0.1');
    expect(outside).toEqual([]);
  });
}

test('another organization typed on the sign-in page: its overview, not the link of the first one', async ({
  page,
}) => {
  await page.goto(`${GLOSSARY}?search=livraison`);
  await page.waitForURL((url) => url.pathname === '/login');
  await signIn(page, 'northern-council');
  await page.waitForURL((url) => url.pathname.startsWith('/northern-council/'));
});
