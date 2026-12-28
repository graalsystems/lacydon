// SPDX-License-Identifier: Apache-2.0
import {
  apiFetch,
  fetchAllPages,
  toPage,
  type JsonPatchOperation,
  type NormalizedPage,
  type SpringPage,
} from '@graal/api';
import { keepPreviousData, queryOptions } from '@tanstack/react-query';

/**
 * Edge devices and enrollments (lot L5) — `device` and `enrollment` tags.
 * TODO generated client: local typed calls as long as C7 has not regenerated `@graal/api`.
 *
 * Journey, read in `DeviceManager` and `EnrollmentManager`:
 *   1. an administrator creates an ENROLLMENT (`POST /enrollments`): the backend issues a device
 *      certificate signed by a root specific to the enrollment;
 *   2. the DEVICE posts its PKCS#12 keystore to `POST /devices` (multipart, public route: review
 *      §1, "`POST /api/v1/devices` is public"); the backend checks the signature, creates the device
 *      and deletes the enrollment.
 * So the console never does step 2: it manages enrollments, then the created devices.
 *
 * `agent` mode (ADR 0085, default): the same response of `POST /enrollments` carries a single-use
 * `code` (24 h) and the `install_command` command to paste on the box; it is the agent that enrolls
 * (`POST /edge/enroll`), then it reports its presence (`online`, `last_seen`, `agent_version`). The code
 * and the command are returned ONCE: never cached, never logged.
 */
export type ContractDevice = {
  id?: string;
  name?: string;
  type?: string;
  description?: string;
  location?: string;
  country?: string;
  created?: string;
  updated?: string;
  target?: { type?: string; subtype?: string; mode?: string; metadata?: Record<string, unknown> };
  allowed_instance_types?: string[];
  labels?: Record<string, string>;
  properties?: Record<string, string>;
  metadata?: Record<string, unknown>;
  /** Set by the PLATFORM administrator only (`DeviceManager#updateDevice`, ADR 0025 "external cluster"). */
  trusted?: boolean;
  /** `agent` or `kubeconfig` (ADR 0085, lot E4), computed by the API; the target (`target`) is no longer published. */
  mode?: string;
  /** `agent` mode only (ADR 0085): signed presence; absent for a `kubeconfig` device. */
  online?: boolean;
  last_seen?: string;
  agent_version?: string;
};

/** `agent` (ADR 0085, default) or `kubeconfig` (ADR 0027, private network) — `KubernetesTarget.mode`. */
export type DeviceMode = 'agent' | 'kubeconfig';

/**
 * The mode of a device: `mode`, which the API computes — it no longer publishes `target` (E6 proof on dev,
 * 2026-10-23: reading `target.mode` displayed "Kubeconfig" for every agent site and cut off the
 * refresh of its presence). `target.mode` is still read for an older response.
 */
export const deviceMode = (device: ContractDevice): DeviceMode =>
  (device.mode ?? device.target?.mode) === 'agent' ? 'agent' : 'kubeconfig';

/** Presence: `online` only exists in agent mode; a `kubeconfig` device is not tracked. */
export type DevicePresence = 'online' | 'offline' | 'untracked';
export const devicePresence = (device: ContractDevice): DevicePresence =>
  device.online === true ? 'online' : device.online === false ? 'offline' : 'untracked';

export type ContractEnrollment = {
  id?: string;
  platform_public_key?: string;
  device_certificate?: string;
  description?: string;
  /** Agent mode (ADR 0085): `XXXX-XXXX`, single use, 24 h; returned ONCE by `POST /enrollments`. */
  code?: string;
  /** The command to paste on the box, which carries the code — returned once. */
  install_command?: string;
  created?: string;
  updated?: string;
  metadata?: Record<string, unknown>;
};

/** Validity period of the enrollment code (protocol v1 §7). */
export const ENROLLMENT_CODE_TTL_MS = 24 * 60 * 60 * 1000;

/** Presence filter of the list: in the URL (`?online=true|false`), absent = all. */
export type OnlineFilter = boolean | undefined;

const enc = encodeURIComponent;
export const DEVICES_PAGE_SIZE = 20;

/**
 * `online`: presence filter of `GET /devices` (ADR 0085, lot E1), sent only when it is
 * set. A `kubeconfig` device (without presence) matches neither `true` nor `false`.
 */
export const listDevices = (params: { page: number; size: number; online?: boolean }, signal?: AbortSignal) =>
  apiFetch<SpringPage<ContractDevice>>({
    url: '/devices',
    method: 'GET',
    params: params.online === undefined ? { page: params.page, size: params.size } : params,
    signal,
  }).then((payload): NormalizedPage<ContractDevice> => toPage(payload));

export const getDevice = (id: string, signal?: AbortSignal) =>
  apiFetch<ContractDevice>({ url: `/devices/${enc(id)}`, method: 'GET', signal });

export const patchDevice = (id: string, operations: JsonPatchOperation[]) =>
  apiFetch<ContractDevice>({ url: `/devices/${enc(id)}`, method: 'PATCH', data: operations });

export const deleteDevice = (id: string) => apiFetch<void>({ url: `/devices/${enc(id)}`, method: 'DELETE' });

/** All the pages: the screen searches and sorts in memory. */
export const listEnrollments = (signal?: AbortSignal): Promise<NormalizedPage<ContractEnrollment>> =>
  fetchAllPages((page) =>
    apiFetch<SpringPage<ContractEnrollment>>({
      url: '/enrollments',
      method: 'GET',
      params: { page, size: 100 },
      signal,
    }),
  );

export type EnrollmentInput = { description?: string; metadata?: Record<string, unknown> };

export const createEnrollment = (input: EnrollmentInput) =>
  apiFetch<ContractEnrollment>({ url: '/enrollments', method: 'POST', data: input, resource: 'enrollment' });

export const deleteEnrollment = (id: string) =>
  apiFetch<void>({ url: `/enrollments/${enc(id)}`, method: 'DELETE' });

export const deviceKeys = {
  devices: (tenant: string, page: number, online?: boolean) =>
    [tenant, 'devices', page, online ?? 'all'] as const,
  every: (tenant: string) => [tenant, 'devices', 'every'] as const,
  /**
   * Waiting for a new site online ("Add an edge site") — OUTSIDE the `devices` prefix:
   * its arrival invalidates the lists without restarting itself.
   */
  arrivals: (tenant: string) => [tenant, 'device-arrivals'] as const,
  device: (tenant: string, id: string) => [tenant, 'device', id] as const,
  enrollments: (tenant: string) => [tenant, 'enrollments'] as const,
};

export const devicesQuery = (tenant: string, page: number, online?: boolean) =>
  queryOptions({
    queryKey: deviceKeys.devices(tenant, page, online),
    queryFn: ({ signal }) =>
      listDevices({ page, size: DEVICES_PAGE_SIZE, ...(online === undefined ? {} : { online }) }, signal),
    placeholderData: keepPreviousData,
  });

/** All the pages, for a field that offers the devices. */
export const everyDeviceQuery = (tenant: string) =>
  queryOptions({
    queryKey: deviceKeys.every(tenant),
    queryFn: ({ signal }) =>
      fetchAllPages((page) =>
        apiFetch<SpringPage<ContractDevice>>({
          url: '/devices',
          method: 'GET',
          params: { page, size: 100 },
          signal,
        }),
      ),
  });

export const deviceQuery = (tenant: string, id: string) =>
  queryOptions({ queryKey: deviceKeys.device(tenant, id), queryFn: ({ signal }) => getDevice(id, signal) });

export const enrollmentsQuery = (tenant: string) =>
  queryOptions({
    queryKey: deviceKeys.enrollments(tenant),
    queryFn: ({ signal }) => listEnrollments(signal),
  });
