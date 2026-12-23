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
 * Devices on the REAL API (ADR 0027): the enrollment issued by the console, the device that
 * enrolls with THIS certificate (the public `POST /devices`, played here outside the browser by
 * `page.request`, as the `devices/agent/` agent would), then the list and the detail.
 *
 * Nothing is simulated. The created device is deleted at the end; it has no kubeconfig (the signed
 * PATCH is the agent's business, proven by `dev/devices/simulate.sh`).
 */
test.skip(!LIVE, 'GRAAL_KC_PASSWORD not set: live smoke test skipped');
test.beforeAll(ensureShots);

const VND = (resource: string) => `application/vnd.graal.systems.v1.${resource}+json`;

async function deleteDevice(page: Page, id: string) {
  const token = await accessToken(page);
  await page.request.fetch(`${ORIGIN}/api/v1/devices/${id}`, {
    method: 'DELETE',
    headers: { Authorization: `Bearer ${token}`, 'X-Tenant': TENANT, Accept: VND('device') },
  });
}

test('devices: enrollment issued by the console, device enrolled with its certificate, list and detail', async ({
  page,
}) => {
  const { errors, resources } = watchConsole(page);
  const deviceName = `Device live ${Date.now()}`;
  await signInLive(page, `/${TENANT}/resources/devices`);
  await expect(page.getByTestId('devices-list')).toBeVisible({ timeout: LIVE_TIMEOUT });
  await shoot(page, 'live-devices');

  // 1. Enrollment, through the screen: real POST /enrollments, certificate (PKCS#12 base64) displayed.
  // Two buttons (header, and empty state when there is no device); grayed out until `/permissions`
  // has returned — 15 s, like governance.spec.ts.
  const enroler = page.getByTestId('resource-list-primary-action').first();
  await expect(enroler).not.toHaveAttribute('aria-disabled', 'true', { timeout: 15_000 });
  await enroler.click();
  await page.waitForURL(new RegExp(`/${TENANT}/resources/devices/enroll`, 'u'));
  // ADR 0085 (lot E4): the PKCS#12 certificate is the collapsed "kubeconfig mode" option.
  await page.getByTestId('enrollment-kubeconfig-toggle').click();
  await page.locator('#field-description').fill(deviceName);
  await page.getByTestId('enrollment-form-submit').click();
  const clientCertificate = page.getByTestId('enrollment-certificate');
  await expect(clientCertificate).toBeVisible({ timeout: LIVE_TIMEOUT });
  // The displayed command (the `graal-device-agent.sh enroll` agent since this workstream): present.
  await expect(page.getByTestId('enrollment-command')).toBeVisible();
  await expect(page.getByTestId('enrollments-list')).toContainText(deviceName, { timeout: LIVE_TIMEOUT });
  const pkcs12 = ((await clientCertificate.locator('pre').first().textContent()) ?? '').trim();
  expect(pkcs12).toMatch(/^[A-Za-z0-9+/]+=*$/u);
  // 2026-10-01 review, item 15: the keystore is an enrollment permission, blurred in the capture.
  await page.addStyleTag({ content: `[data-testid="enrollment-certificate"] pre { filter: blur(6px); }` });
  await shoot(page, 'live-device-enrollment');

  // 2. The device enrolls: PUBLIC POST /devices (no token), the keystore as multipart.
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
  const device = (await enrole.json()) as { id: string; name: string; private_key?: string };
  expect(device.name).toBe(deviceName);
  expect(device.private_key).toBeTruthy();
  // The same certificate is only used once.
  const again = await page.request.post(`${ORIGIN}/api/v1/devices`, {
    headers: { Accept: VND('device'), 'X-Tenant': TENANT },
    multipart: {
      certificate: {
        name: 'device.p12',
        mimeType: 'application/x-pkcs12',
        buffer: Buffer.from(pkcs12, 'base64'),
      },
    },
  });
  expect(again.status()).toBe(400);

  try {
    // 3. The list, then the detail, through the screen.
    await page.goto(`${ORIGIN}/${TENANT}/resources/devices`);
    await expect(page.getByTestId('devices-list')).toContainText(deviceName, { timeout: LIVE_TIMEOUT });
    await page.getByRole('link', { name: deviceName }).click();
    await page.waitForURL(new RegExp(`/resources/devices/${device.id}`, 'u'));
    await expect(page.getByTestId('device-summary')).toBeVisible({ timeout: LIVE_TIMEOUT });
    await expect(page.getByRole('heading', { name: deviceName })).toBeVisible();
    await shoot(page, 'live-device-detail');
  } finally {
    await deleteDevice(page, device.id);
  }

  expect(resources).toEqual([]);
  expect(errors).toEqual([]);
});
