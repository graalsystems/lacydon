// SPDX-License-Identifier: Apache-2.0
import { MEDIA } from '../api/media.ts';
import { defineTool } from './types.ts';
import { id, items, paged, pageQuery, pageShape, pick, withNotFoundHint } from './shared.ts';

/**
 * Les devices edge (ADR 0085, lot E5, 2026-10-19) : deux LECTURES, rien d'autre.
 *
 * Enrôler un device (code à usage unique, commande d'installation), le supprimer, le déclarer
 * `trusted` restent des gestes humains (ADR 0027 M12, ADR 0085 « Le parcours ») : aucun outil ne
 * les expose, et `test/contract.test.ts` refuse qu'un outil appelle `createDevice`,
 * `createEnrollment`, `enrollEdgeDevice`, `updateDevice` ou `deleteDeviceById`.
 *
 * Projection stricte, première barrière : ne sortent que les champs nommés ci-dessous. La clé privée
 * (`private_key`, rendue une fois par `POST /devices`), le `kubeconfig` et le `context` de la cible,
 * `properties` et `metadata` (où un device ancien a pu ranger un certificat ou un mot de passe) ne
 * sont JAMAIS recopiés. Le filet `redactSecrets` (`src/api/redact.ts`) est la seconde barrière.
 */

/** Le mode d'un device (ADR 0085 §8) : `agent` (MQTT, la plateforme n'entre pas sur le site) ou `kubeconfig`. */
type DeviceMode = 'agent' | 'kubeconfig';

type DeviceBody = {
  mode?: unknown;
  target?: unknown;
  online?: unknown;
  last_seen?: unknown;
  agent_version?: unknown;
};

/**
 * Le champ `mode` que l'API calcule (ADR 0085, lot E4) : elle ne publie plus la cible d'un site agent
 * (preuve E6 sur dev, 2026-10-23 : lire `target.mode` rendait `null` pour tout site agent). À défaut,
 * `target.mode` d'une réponse plus ancienne, lu comme le backend (`DeviceModes.isAgent`) : `agent`,
 * casse ignorée ; toute autre cible est poussée par kubeconfig (ADR 0027). Sans l'un ni l'autre : inconnu.
 */
function modeOf(device: DeviceBody): DeviceMode | null {
  const target =
    device.target && typeof device.target === 'object' ? (device.target as { mode?: unknown }) : null;
  const mode = typeof device.mode === 'string' ? device.mode : target ? target.mode : undefined;
  if (mode === undefined) return null;
  return typeof mode === 'string' && mode.toLowerCase() === 'agent' ? 'agent' : 'kubeconfig';
}

/**
 * Les champs de présence (lecture seule, ADR 0085) : absents d'un device `kubeconfig`, ils sortent
 * en `null` plutôt que d'être omis, pour qu'un agent ne confonde pas « hors ligne » et « inconnu ».
 */
function presence(device: DeviceBody) {
  return {
    online: typeof device.online === 'boolean' ? device.online : null,
    last_seen: typeof device.last_seen === 'string' ? device.last_seen : null,
    agent_version: typeof device.agent_version === 'string' ? device.agent_version : null,
  };
}

/** La ligne d'une liste : ce qu'il faut pour choisir où lancer un run. */
function summary(device: DeviceBody) {
  return {
    ...pick(device, ['id', 'name', 'location', 'country']),
    mode: modeOf(device),
    ...presence(device),
    trusted: (device as { trusted?: unknown }).trusted === true,
    ...pick(device, ['labels']),
  };
}

/** La fiche : la ligne, plus la description, les types d'instance admis et la cible SANS ses identifiants. */
function sheet(device: DeviceBody) {
  return {
    ...pick(device, ['id', 'name', 'type', 'description', 'location', 'country']),
    mode: modeOf(device),
    ...presence(device),
    trusted: (device as { trusted?: unknown }).trusted === true,
    ...pick(device, ['labels', 'allowed_instance_types', 'created', 'updated']),
    // La cible porte le kubeconfig (mode `kubeconfig`) : seuls son type et son sous-type sortent.
    ...(device.target ? { target: pick(device.target, ['type', 'subtype']) } : {}),
  };
}

const RUN_ON_DEVICE =
  'To run a job on a device, pass its `id` as `device_id` to `run_job` (instead of `infrastructure_id`): a ' +
  'device in `agent` mode runs only python, docker, bash and notebook jobs, and a run sent while it is offline ' +
  'waits for the link (24 h) before failing with RUN_EXPIRED.';

export const listDevices = defineTool({
  name: 'list_devices',
  title: 'List edge devices',
  description:
    'List the edge devices (on-site boxes) of the current tenant, to choose where a job runs outside the ' +
    'platform clusters. Each line gives id, name, location, mode (`agent`: listens for signed orders over MQTT; ' +
    '`kubeconfig`: pushed through its apiserver), online, last_seen and agent_version (null for a `kubeconfig` ' +
    'device), trusted (may receive the identity of a job) and labels. Read-only: enrolling, trusting or deleting a ' +
    'device stays a human gesture in the console. ' +
    RUN_ON_DEVICE,
  readOnly: true,
  inputShape: { ...pageShape },
  operations: [{ method: 'GET', path: '/devices', operationId: 'findDevices' }],
  async run(context, args) {
    const { data } = await context.api.call<unknown>({
      method: 'GET',
      path: '/devices',
      query: pageQuery(args),
      accept: MEDIA.device,
    });
    return paged<DeviceBody>(items<unknown>(data), 'devices', summary);
  },
});

export const getDevice = defineTool({
  name: 'get_device',
  title: 'Get an edge device',
  description:
    'The sheet of one edge device: name, type, description, location, mode (`agent` or `kubeconfig`), online, ' +
    'last_seen, agent_version, trusted, labels, allowed instance types, target type. Never returns a key, a ' +
    'certificate nor a kubeconfig. Use it to check that a device is online before a run. ' +
    RUN_ON_DEVICE,
  readOnly: true,
  inputShape: { device_id: id('Device id (see `list_devices`).') },
  operations: [{ method: 'GET', path: '/devices/{deviceId}', operationId: 'findDeviceByDeviceId' }],
  async run(context, args) {
    const { data } = await withNotFoundHint(
      context.api.call<DeviceBody>({
        method: 'GET',
        path: `/devices/${encodeURIComponent(args.device_id)}`,
        accept: MEDIA.device,
      }),
      'Use list_devices to find the id of an existing device.',
    );
    return { device: sheet(data ?? {}) };
  },
});

export const deviceReadTools = [listDevices, getDevice];
