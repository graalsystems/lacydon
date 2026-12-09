// SPDX-License-Identifier: Apache-2.0
import { expect, test, type Page } from '@playwright/test';
import {
  accessToken,
  ensureShots,
  LIVE,
  LIVE_TIMEOUT,
  ORIGIN,
  shoot,
  signInLive,
  TENANT,
  watchConsole,
} from './live';

/**
 * Appareils sur la VRAIE API (ADR 0027) : l'enrôlement émis par la console, l'appareil qui
 * s'enrôle avec CE certificat (le `POST /devices` public, joué ici hors du navigateur par
 * `page.request`, comme le ferait l'agent `devices/agent/`), puis la liste et le détail.
 *
 * Rien n'est simulé. L'appareil créé est supprimé à la fin ; il n'a pas de kubeconfig (le PATCH
 * signé est l'affaire de l'agent, prouvé par `dev/devices/simulate.sh`).
 */
test.skip(!LIVE, 'GRAAL_KC_PASSWORD absent : smoke live sauté');
test.beforeAll(ensureShots);

const VND = (resource: string) => `application/vnd.graal.systems.v1.${resource}+json`;

async function deleteDevice(page: Page, id: string) {
  const token = await accessToken(page);
  await page.request.fetch(`${ORIGIN}/api/v1/devices/${id}`, {
    method: 'DELETE',
    headers: { Authorization: `Bearer ${token}`, 'X-Tenant': TENANT, Accept: VND('device') },
  });
}

test('appareils : enrôlement émis par la console, appareil enrôlé avec son certificat, liste et détail', async ({
  page,
}) => {
  const { errors, resources } = watchConsole(page);
  const nom = `Appareil live ${Date.now()}`;
  await signInLive(page, `/${TENANT}/resources/devices`);
  await expect(page.getByTestId('devices-list')).toBeVisible({ timeout: LIVE_TIMEOUT });
  await shoot(page, 'live-appareils');

  // 1. L'enrôlement, par l'écran : POST /enrollments réel, certificat (PKCS#12 base64) affiché.
  // Deux boutons (en-tête, et état vide quand aucun appareil) ; grisés tant que `/permissions`
  // n'est pas revenu — 15 s, comme gouvernance.spec.ts.
  const enroler = page.getByTestId('resource-list-primary-action').first();
  await expect(enroler).not.toHaveAttribute('aria-disabled', 'true', { timeout: 15_000 });
  await enroler.click();
  await page.waitForURL(new RegExp(`/${TENANT}/resources/devices/enroll`, 'u'));
  // ADR 0085 (lot E4) : le certificat PKCS#12 est l'option repliée « mode kubeconfig ».
  await page.getByTestId('enrollment-kubeconfig-toggle').click();
  await page.locator('#field-description').fill(nom);
  await page.getByTestId('enrollment-form-submit').click();
  const certificat = page.getByTestId('enrollment-certificate');
  await expect(certificat).toBeVisible({ timeout: LIVE_TIMEOUT });
  // La commande affichée (l'agent `graal-device-agent.sh enroll` depuis ce chantier) : présente.
  await expect(page.getByTestId('enrollment-command')).toBeVisible();
  await expect(page.getByTestId('enrollments-list')).toContainText(nom, { timeout: LIVE_TIMEOUT });
  const pkcs12 = ((await certificat.locator('pre').first().textContent()) ?? '').trim();
  expect(pkcs12).toMatch(/^[A-Za-z0-9+/]+=*$/u);
  // Revue du 2026-10-01, point 15 : le magasin est un droit d'enrôlement, flouté dans la capture.
  await page.addStyleTag({ content: `[data-testid="enrollment-certificate"] pre { filter: blur(6px); }` });
  await shoot(page, 'live-appareil-enrolement');

  // 2. L'appareil s'enrôle : POST /devices PUBLIC (aucun jeton), le magasin en multipart.
  const enrole = await page.request.post(`${ORIGIN}/api/v1/devices`, {
    headers: { Accept: VND('device'), 'X-Tenant': TENANT },
    multipart: {
      certificate: {
        name: 'device.p12',
        mimeType: 'application/x-pkcs12',
        buffer: Buffer.from(pkcs12, 'base64'),
      },
    },
  });
  expect(enrole.status()).toBe(201);
  const appareil = (await enrole.json()) as { id: string; name: string; private_key?: string };
  expect(appareil.name).toBe(nom);
  expect(appareil.private_key).toBeTruthy();
  // Le même certificat ne sert qu'une fois.
  const encore = await page.request.post(`${ORIGIN}/api/v1/devices`, {
    headers: { Accept: VND('device'), 'X-Tenant': TENANT },
    multipart: {
      certificate: {
        name: 'device.p12',
        mimeType: 'application/x-pkcs12',
        buffer: Buffer.from(pkcs12, 'base64'),
      },
    },
  });
  expect(encore.status()).toBe(400);

  try {
    // 3. La liste, puis le détail, par l'écran.
    await page.goto(`${ORIGIN}/${TENANT}/resources/devices`);
    await expect(page.getByTestId('devices-list')).toContainText(nom, { timeout: LIVE_TIMEOUT });
    await page.getByRole('link', { name: nom }).click();
    await page.waitForURL(new RegExp(`/resources/devices/${appareil.id}`, 'u'));
    await expect(page.getByTestId('device-summary')).toBeVisible({ timeout: LIVE_TIMEOUT });
    await expect(page.getByRole('heading', { name: nom })).toBeVisible();
    await shoot(page, 'live-appareil-detail');
  } finally {
    await deleteDevice(page, appareil.id);
  }

  expect(resources).toEqual([]);
  expect(errors).toEqual([]);
});
