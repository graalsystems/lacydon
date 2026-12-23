// SPDX-License-Identifier: Apache-2.0
import { error, page, type FakeRequest, type FakeResponse } from './fake-api.ts';
import type { ExtraContext } from './fake-extra.ts';

/**
 * Routes of the fake `graal-api` for the edge device tools (ADR 0085, lot E5, 2026-10-19):
 * `GET /devices` (Spring page, `page`/`size`) and `GET /devices/{deviceId}` (404 `DEVICE_NOT_FOUND`,
 * like `DeviceHandler.findDeviceById`). Shapes: the `Device` schema of `merged.yaml`.
 *
 * The responses **deliberately** carry what an administrator's `Internal` view can return
 * and worse: the device's private key, the kubeconfig of its target, a certificate and an install
 * command stored in `metadata`, a password in `properties`. This is what proves, in
 * `test/tools-more.test.ts`, that the projection of `list_devices` and `get_device` lets none of it
 * out. (No PEM header: the repository's anti-secrets hook would refuse it, and that is intended.)
 *
 * Loaded by `fake-extra.ts` (intentional import cycle, like `fake-data.ts`): nothing from `fake-extra.ts`
 * is read when this module loads, only its types.
 */

/** Values planted in the responses of this fake: none must come out of a tool. */
export const DEVICE_PLANTED = {
  privateKey: 'device-private-key-must-not-leak',
  kubeconfig: 'kubeconfig-device-must-not-leak',
  certificate: 'device-certificate-must-not-leak',
  enrollmentCode: 'K7QM-3XRT',
  installCommand: 'install-device-must-not-leak --code K7QM-3XRT',
  propertyPassword: 'device-property-password-must-not-leak',
} as const;

type Route = {
  method: string;
  pattern: RegExp;
  operationId: string;
  handle: (request: FakeRequest, params: string[], context: ExtraContext) => FakeResponse;
};

const ok = (body: unknown): FakeResponse => ({
  status: 200,
  headers: { 'Content-Type': 'application/vnd.graal.systems.v1.device+json' },
  body,
});

/** One device enrolled by code (`agent` mode), another pushed by kubeconfig (ADR 0027). */
export const DEVICES: ReadonlyArray<Record<string, unknown> & { id: string }> = [
  {
    id: 'dev_metz01',
    name: 'substation-metz',
    type: 'edge',
    description: 'Box of the Metz substation.',
    location: 'Metz',
    country: 'FR',
    created: '2026-10-19T07:00:00Z',
    updated: '2026-10-19T07:00:00Z',
    // Like the API (ADR 0085, lot E4): `mode` computed, the target of an agent site is not published.
    mode: 'agent',
    private_key: DEVICE_PLANTED.privateKey,
    trusted: false,
    allowed_instance_types: ['edge-small'],
    labels: { site: 'metz', role: 'sensors' },
    properties: { broker_password: DEVICE_PLANTED.propertyPassword },
    online: true,
    last_seen: '2026-10-19T08:59:30Z',
    agent_version: '0.1.0',
    metadata: {
      device_certificate: DEVICE_PLANTED.certificate,
      install: { code: DEVICE_PLANTED.enrollmentCode, install_command: DEVICE_PLANTED.installCommand },
    },
  },
  {
    id: 'dev_nancy02',
    name: 'workshop-nancy',
    type: 'k3s',
    location: 'Nancy',
    country: 'FR',
    created: '2026-10-01T07:00:00Z',
    updated: '2026-10-02T07:00:00Z',
    mode: 'kubeconfig',
    target: {
      type: 'kubernetes',
      mode: 'kubeconfig',
      context: 'atelier',
      kubeconfig: DEVICE_PLANTED.kubeconfig,
    },
    trusted: true,
    labels: { site: 'nancy' },
  },
];

export const DEVICE_ROUTES: Route[] = [
  {
    method: 'GET',
    pattern: /^\/devices$/,
    operationId: 'findDevices',
    handle: (request) =>
      ok(
        page([...DEVICES], Number(request.query.get('page') ?? 0), Number(request.query.get('size') ?? 200)),
      ),
  },
  {
    method: 'GET',
    pattern: /^\/devices\/([^/]+)$/,
    operationId: 'findDeviceByDeviceId',
    handle: (_request, [deviceId]) => {
      const device = DEVICES.find((item) => item.id === deviceId);
      return device ? ok(device) : error(404, 'DEVICE_NOT_FOUND', `Device id ${deviceId} doesn't exist`);
    },
  },
];
