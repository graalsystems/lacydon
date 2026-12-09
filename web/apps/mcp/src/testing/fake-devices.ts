// SPDX-License-Identifier: Apache-2.0
import { error, page, type FakeRequest, type FakeResponse } from './fake-api.ts';
import type { ExtraContext } from './fake-extra.ts';

/**
 * Routes du faux `graal-api` pour les outils des devices edge (ADR 0085, lot E5, 2026-10-19) :
 * `GET /devices` (page Spring, `page`/`size`) et `GET /devices/{deviceId}` (404 `DEVICE_NOT_FOUND`,
 * comme `DeviceHandler.findDeviceById`). Formes : le schéma `Device` de `merged.yaml`.
 *
 * Les réponses portent **volontairement** ce que la vue `Internal` d'un administrateur peut rendre
 * et pire : la clé privée du device, le kubeconfig de sa cible, un certificat et une commande
 * d'installation rangés dans `metadata`, un mot de passe dans `properties`. C'est ce qui prouve, dans
 * `test/tools-more.test.ts`, que la projection de `list_devices` et `get_device` n'en laisse rien
 * sortir. (Pas d'en-tête PEM : le hook anti-secrets du dépôt le refuserait, et c'est voulu.)
 *
 * Chargé par `fake-extra.ts` (cycle d'import voulu, comme `fake-data.ts`) : rien de `fake-extra.ts`
 * n'est lu au chargement de ce module, seulement ses types.
 */

/** Valeurs plantées dans les réponses de ce faux : aucune ne doit sortir d'un outil. */
export const DEVICE_PLANTED = {
  privateKey: 'cle-privee-device-ne-doit-pas-sortir',
  kubeconfig: 'kubeconfig-device-ne-doit-pas-sortir',
  certificate: 'certificat-device-ne-doit-pas-sortir',
  enrollmentCode: 'K7QM-3XRT',
  installCommand: 'install-device-ne-doit-pas-sortir --code K7QM-3XRT',
  propertyPassword: 'mot-de-passe-propriete-device-ne-doit-pas-sortir',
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

/** Un device enrôlé par code (mode `agent`), un autre poussé par kubeconfig (ADR 0027). */
export const DEVICES: ReadonlyArray<Record<string, unknown> & { id: string }> = [
  {
    id: 'dev_metz01',
    name: 'poste-source-metz',
    type: 'edge',
    description: 'Boîtier du poste source de Metz.',
    location: 'Metz',
    country: 'FR',
    created: '2026-10-19T07:00:00Z',
    updated: '2026-10-19T07:00:00Z',
    // Comme l'API (ADR 0085, lot E4) : `mode` calculé, la cible d'un site agent n'est pas publiée.
    mode: 'agent',
    private_key: DEVICE_PLANTED.privateKey,
    trusted: false,
    allowed_instance_types: ['edge-small'],
    labels: { site: 'metz', role: 'capteurs' },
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
    name: 'atelier-nancy',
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
