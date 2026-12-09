// SPDX-License-Identifier: Apache-2.0
import { apiFetch, toPage, type JsonPatchOperation, type NormalizedPage, type SpringPage } from '@graal/api';
import { keepPreviousData, queryOptions } from '@tanstack/react-query';

/**
 * Appareils en périphérie et enrôlements (lot L5) — tags `device` et `enrollment`.
 * TODO client généré : appels typés locaux tant que C7 n'a pas régénéré `@graal/api`.
 *
 * Parcours, lu dans `DeviceManager` et `EnrollmentManager` :
 *   1. un administrateur crée un ENRÔLEMENT (`POST /enrollments`) : le backend émet un certificat
 *      d'appareil signé par une racine propre à l'enrôlement ;
 *   2. l'APPAREIL poste son magasin PKCS#12 sur `POST /devices` (multipart, route publique : revue
 *      §1, « `POST /api/v1/devices` est public ») ; le backend vérifie la signature, crée l'appareil
 *      et supprime l'enrôlement.
 * La console ne fait donc jamais l'étape 2 : elle gère les enrôlements, puis les appareils créés.
 *
 * Mode `agent` (ADR 0085, défaut) : la même réponse de `POST /enrollments` porte un `code` à usage
 * unique (24 h) et la commande `install_command` à coller sur le boîtier ; c'est l'agent qui s'enrôle
 * (`POST /edge/enroll`), puis il signale sa présence (`online`, `last_seen`, `agent_version`). Le code
 * et la commande sont rendus UNE fois : jamais mis en cache, jamais journalisés.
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
  /** Posé par l'administrateur de la PLATEFORME seul (`DeviceManager#updateDevice`, ADR 0025 « cluster externe »). */
  trusted?: boolean;
  /** `agent` ou `kubeconfig` (ADR 0085, lot E4), calculé par l'API ; la cible (`target`) n'est plus publiée. */
  mode?: string;
  /** Mode `agent` seulement (ADR 0085) : présence signée ; absent pour un appareil `kubeconfig`. */
  online?: boolean;
  last_seen?: string;
  agent_version?: string;
};

/** `agent` (ADR 0085, par défaut) ou `kubeconfig` (ADR 0027, réseau privé) — `KubernetesTarget.mode`. */
export type DeviceMode = 'agent' | 'kubeconfig';

/**
 * Le mode d'un appareil : `mode`, que l'API calcule — elle ne publie plus `target` (preuve E6 sur dev,
 * 2026-10-23 : lire `target.mode` affichait « Kubeconfig » pour tout site agent et coupait le
 * rafraîchissement de sa présence). `target.mode` reste lu pour une réponse plus ancienne.
 */
export const deviceMode = (device: ContractDevice): DeviceMode =>
  (device.mode ?? device.target?.mode) === 'agent' ? 'agent' : 'kubeconfig';

/** Présence : `online` n'existe qu'en mode agent ; un appareil `kubeconfig` n'est pas suivi. */
export type DevicePresence = 'online' | 'offline' | 'untracked';
export const devicePresence = (device: ContractDevice): DevicePresence =>
  device.online === true ? 'online' : device.online === false ? 'offline' : 'untracked';

export type ContractEnrollment = {
  id?: string;
  platform_public_key?: string;
  device_certificate?: string;
  description?: string;
  /** Mode agent (ADR 0085) : `XXXX-XXXX`, usage unique, 24 h — rendu UNE fois par `POST /enrollments`. */
  code?: string;
  /** La commande à coller sur le boîtier, qui porte le code — rendue une fois. */
  install_command?: string;
  created?: string;
  updated?: string;
  metadata?: Record<string, unknown>;
};

/** Durée de validité du code d'enrôlement (protocole v1 §7). */
export const ENROLLMENT_CODE_TTL_MS = 24 * 60 * 60 * 1000;

/** Filtre de présence de la liste : dans l'URL (`?online=true|false`), absent = tous. */
export type OnlineFilter = boolean | undefined;

const enc = encodeURIComponent;
export const DEVICES_PAGE_SIZE = 20;

/**
 * `online` : filtre de présence de `GET /devices` (ADR 0085, lot E1), envoyé seulement quand il est
 * posé. Un appareil `kubeconfig` (sans présence) ne répond ni à `true` ni à `false`.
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

export const listEnrollments = (signal?: AbortSignal) =>
  apiFetch<SpringPage<ContractEnrollment>>({
    url: '/enrollments',
    method: 'GET',
    params: { page: 0, size: 100 },
    signal,
  }).then((payload): NormalizedPage<ContractEnrollment> => toPage(payload));

export type EnrollmentInput = { description?: string; metadata?: Record<string, unknown> };

export const createEnrollment = (input: EnrollmentInput) =>
  apiFetch<ContractEnrollment>({ url: '/enrollments', method: 'POST', data: input, resource: 'enrollment' });

export const deleteEnrollment = (id: string) =>
  apiFetch<void>({ url: `/enrollments/${enc(id)}`, method: 'DELETE' });

export const deviceKeys = {
  devices: (tenant: string, page: number, online?: boolean) =>
    [tenant, 'devices', page, online ?? 'all'] as const,
  /**
   * L'attente d'un nouveau site en ligne (« Ajouter un site edge ») — HORS du préfixe `devices` :
   * son arrivée invalide les listes sans se relancer elle-même.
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

export const deviceQuery = (tenant: string, id: string) =>
  queryOptions({ queryKey: deviceKeys.device(tenant, id), queryFn: ({ signal }) => getDevice(id, signal) });

export const enrollmentsQuery = (tenant: string) =>
  queryOptions({
    queryKey: deviceKeys.enrollments(tenant),
    queryFn: ({ signal }) => listEnrollments(signal),
  });
