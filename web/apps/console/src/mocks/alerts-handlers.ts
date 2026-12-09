// SPDX-License-Identifier: Apache-2.0
import { http, HttpResponse } from 'msw';
import { NOW } from '@/features/design-lab/fixtures';
import { runtimeEnv } from '@/lib/env';
import { db } from './db';
import { MOCK_JOB_ID } from './social-db';

/**
 * Handlers MSW des alertes d'un job (chantier P2 « alertes produit », 2026-10-19), comme le backend :
 *   - à l'écriture d'un job (`PATCH /jobs/{id}`), un webhook sans `id` en reçoit un et un secret,
 *     rendu dans CETTE réponse seulement ; l'état gardé n'a jamais de secret (un secret envoyé par le
 *     client est ignoré) ;
 *   - une notification de type `ai` répond 501 `feature_disabled` ;
 *   - `GET /jobs/{jobId}/notification-deliveries` : les derniers envois, du plus récent au plus ancien.
 */
const JSON_HEADERS = { 'Content-Type': 'application/json' };
const ERROR_HEADERS = { 'Content-Type': 'application/vnd.graal.systems.v1.error+json' };
const route = (path: string) => `${runtimeEnv().apiUrl.replace(/\/+$/u, '')}${path}`;

type Delivery = Record<string, unknown> & { id: string; source_id: string; created: string };
type Notification = Record<string, unknown> & { type?: string; id?: string; secret?: string };
const EVENTS = ['on_start', 'on_success', 'on_failure', 'on_alert'] as const;

const iso = (minutesAgo: number) => new Date(NOW.getTime() - minutesAgo * 60_000).toISOString();

function seed(): Delivery[] {
  const base = {
    source_kind: 'job',
    source_id: MOCK_JOB_ID,
    type: 'webhook',
    notification_id: 'ntf_ops_failure',
  };
  return [
    {
      ...base,
      id: 'dlv_003',
      run_id: 'run_conso_42',
      event: 'run.failed',
      outcome: 'delivered',
      attempts: 2,
      status_code: 204,
      destination: 'https://hooks.energie.example/graal',
      duration_ms: 1_240,
      created: iso(12),
    },
    {
      ...base,
      id: 'dlv_002',
      run_id: 'run_conso_41',
      event: 'run.failed',
      outcome: 'failed',
      attempts: 4,
      status_code: 503,
      destination: 'https://hooks.energie.example/graal',
      duration_ms: 7_310,
      created: iso(180),
    },
    {
      ...base,
      id: 'dlv_001',
      type: 'mail',
      notification_id: undefined,
      run_id: 'run_conso_40',
      event: 'run.complete',
      outcome: 'delivered',
      attempts: 1,
      duration_ms: 310,
      created: iso(1_440),
    },
  ].map(
    (item) => Object.fromEntries(Object.entries(item).filter(([, value]) => value !== undefined)) as Delivery,
  );
}

let deliveries = seed();
let sequence = 0;

export const resetAlertsMock = () => {
  deliveries = seed();
  sequence = 0;
};

const hex = (bytes: number) =>
  Array.from(crypto.getRandomValues(new Uint8Array(bytes)), (value) =>
    value.toString(16).padStart(2, '0'),
  ).join('');

/** Le corps d'un PATCH déclare-t-il une notification `ai` (jamais implémentée) ? */
export function declaresAi(operations: { value?: unknown }[]): boolean {
  return JSON.stringify(operations.map((operation) => operation.value ?? null)).includes('"type":"ai"');
}

export const featureDisabled = () =>
  HttpResponse.json(
    {
      code: 'feature_disabled',
      message: 'La fonction « notifications.ai » n’est pas activée sur cette installation.',
    },
    { status: 501, headers: ERROR_HEADERS },
  );

/**
 * Après l'écriture : ids et secrets des webhooks nouveaux. Modifie l'objet GARDÉ (ids, aucun secret)
 * et rend une COPIE pour la réponse, avec les secrets créés.
 */
/** Les webhooks sans `id` d'un job AVANT l'écriture (`url méthode`) : renvoyés tels quels, ils restent sans secret. */
export function legacyWebhooks(job: object | undefined): string[] {
  const notifications = ((job as { notifications?: unknown } | undefined)?.notifications ?? {}) as Partial<
    Record<(typeof EVENTS)[number], Notification[]>
  >;
  return EVENTS.flatMap((event) => notifications[event] ?? [])
    .filter((item) => item.type === 'webhook' && !item.id)
    .map(fingerprint);
}

const fingerprint = (item: Notification) =>
  `${String(item['url'] ?? '')} ${String(item['method'] ?? 'POST').toUpperCase()}`;

export function revealOnce<T extends object>(stored: T, legacy: string[] = []): T {
  const remaining = [...legacy];
  const notifications = ((stored as { notifications?: unknown }).notifications ?? {}) as Partial<
    Record<(typeof EVENTS)[number], Notification[]>
  >;
  const created = new Map<string, string>();
  for (const event of EVENTS) {
    for (const notification of notifications[event] ?? []) {
      delete notification.secret;
      if (notification.type === 'webhook' && !notification.id) {
        // Comme `NotificationSecrets` : un webhook d'avant renvoyé tel quel reste sans id ni secret.
        const index = remaining.indexOf(fingerprint(notification));
        if (index >= 0) {
          remaining.splice(index, 1);
          continue;
        }
        sequence += 1;
        notification.id = `ntf_${String(sequence).padStart(3, '0')}_${hex(4)}`;
        created.set(notification.id, hex(32));
      }
    }
  }
  const copy = structuredClone(stored);
  const copied = ((copy as { notifications?: unknown }).notifications ?? {}) as Partial<
    Record<(typeof EVENTS)[number], Notification[]>
  >;
  for (const event of EVENTS) {
    for (const notification of copied[event] ?? []) {
      const secret = notification.id ? created.get(notification.id) : undefined;
      if (secret) notification.secret = secret;
    }
  }
  return copy;
}

export function alertsHandlers() {
  return [
    http.get(route('/jobs/:jobId/notification-deliveries'), ({ params }) => {
      const jobId = String(params['jobId']);
      if (!db.job(jobId))
        return HttpResponse.json(
          { code: 'job_not_found', message: 'Job inconnu.' },
          { status: 404, headers: ERROR_HEADERS },
        );
      const list = deliveries
        .filter((item) => item.source_id === jobId)
        .sort((a, b) => b.created.localeCompare(a.created));
      return HttpResponse.json(list, { headers: JSON_HEADERS });
    }),
  ];
}
