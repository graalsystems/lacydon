// SPDX-License-Identifier: Apache-2.0
import { MEDIA } from '../api/media.ts';
import { defineTool } from './types.ts';
import { id, items, paged, pageQuery, pageShape, pick, withNotFoundHint } from './shared.ts';

/**
 * Edge devices (ADR 0085, lot E5, 2026-10-19): two READS, nothing else.
 *
 * Enrolling a device (single-use code, install command), deleting it, declaring it
 * `trusted` remain human actions (ADR 0027 M12, ADR 0085 "The journey"): no tool exposes
 * them, and `test/contract.test.ts` refuses that a tool call `createDevice`,
 * `createEnrollment`, `enrollEdgeDevice`, `updateDevice` or `deleteDeviceById`.
 *
 * Strict projection, first barrier: only the fields named below come out. The private key
 * (`private_key`, returned once by `POST /devices`), the `kubeconfig` and `context` of the target,
 * `properties` and `metadata` (where an old device may have stored a certificate or a password) are
 * NEVER copied. The `redactSecrets` net (`src/api/redact.ts`) is the second barrier.
 */

/** The mode of a device (ADR 0085 §8): `agent` (MQTT, the platform does not get into the site) or `kubeconfig`. */
type DeviceMode = 'agent' | 'kubeconfig';

type DeviceBody = {
  mode?: unknown;
  target?: unknown;
  online?: unknown;
  last_seen?: unknown;
  agent_version?: unknown;
};

/**
 * The `mode` field computed by the API (ADR 0085, lot E4): it no longer publishes the target of an agent site
 * (E6 proof on dev, 2026-10-23: reading `target.mode` returned `null` for every agent site). Failing that,
 * `target.mode` of an older response, read like the backend does (`DeviceModes.isAgent`): `agent`,
 * case ignored; any other target is pushed by kubeconfig (ADR 0027). Without either: unknown.
 */
function modeOf(device: DeviceBody): DeviceMode | null {
  const target =
    device.target && typeof device.target === 'object' ? (device.target as { mode?: unknown }) : null;
  const mode = typeof device.mode === 'string' ? device.mode : target ? target.mode : undefined;
  if (mode === undefined) return null;
  return typeof mode === 'string' && mode.toLowerCase() === 'agent' ? 'agent' : 'kubeconfig';
}

/**
 * The presence fields (read-only, ADR 0085): absent from a `kubeconfig` device, they come out
 * as `null` rather than being omitted, so that an agent does not confuse "offline" with "unknown".
 */
function presence(device: DeviceBody) {
  return {
    online: typeof device.online === 'boolean' ? device.online : null,
    last_seen: typeof device.last_seen === 'string' ? device.last_seen : null,
    agent_version: typeof device.agent_version === 'string' ? device.agent_version : null,
  };
}

/** A list row: what it takes to choose where to launch a run. */
function summary(device: DeviceBody) {
  return {
    ...pick(device, ['id', 'name', 'location', 'country']),
    mode: modeOf(device),
    ...presence(device),
    trusted: (device as { trusted?: unknown }).trusted === true,
    ...pick(device, ['labels']),
  };
}

/** The record: the row, plus the description, the allowed instance types and the target WITHOUT its credentials. */
function sheet(device: DeviceBody) {
  return {
    ...pick(device, ['id', 'name', 'type', 'description', 'location', 'country']),
    mode: modeOf(device),
    ...presence(device),
    trusted: (device as { trusted?: unknown }).trusted === true,
    ...pick(device, ['labels', 'allowed_instance_types', 'created', 'updated']),
    // The target carries the kubeconfig (`kubeconfig` mode): only its type and subtype come out.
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
