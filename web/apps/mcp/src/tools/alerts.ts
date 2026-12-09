// SPDX-License-Identifier: Apache-2.0
import type { JsonPatchOperation } from '@graal/api';
import { z } from 'zod';
import { JSON_PATCH, MEDIA } from '../api/media.ts';
import { RevealedSecret } from '../api/redact.ts';
import { recipientsFor } from '../notify.ts';
import { assertProjectAllowed, defineTool } from './types.ts';
import { id, notification, NOTIFY_OPERATIONS } from './shared.ts';

/**
 * Les alertes d'un job (chantier P2 « alertes produit », 2026-10-19 — ADR 0081, amendement du
 * 2026-10-19) : un seul outil, `set_job_notifications`, qui REMPLACE les alertes d'un job par un
 * JSON Patch `add /notifications` sur le contrat existant (`updateJob`).
 *
 * - Un webhook désigné par son `id` (rendu par `get_job`) garde son secret de signature et ses
 *   en-têtes (souvent un jeton du destinataire, que l'agent ne voit pas) ; un webhook sans `id` en
 *   reçoit un, et un secret que l'API ne rend QU'UNE fois : c'est la seconde exception au filet
 *   anti-secrets après `create_trigger` (`revealsSecret`), pour la même raison — sans lui, l'alerte
 *   serait signée d'un secret que personne n'a.
 * - Les alertes Event Hub en place sont gardées telles quelles : leur chaîne de connexion porte une
 *   clé, l'agent ne la lit ni ne l'écrit. Le type `ai` n'est pas proposé (l'API répond 501).
 * - La notification « Agent » ne porte jamais de secret ni d'URL de webhook.
 */
const EVENTS = ['on_start', 'on_success', 'on_failure'] as const;
type Event = (typeof EVENTS)[number];

const webhookShape = z.object({
  type: z.literal('webhook'),
  id: z
    .string()
    .min(1)
    .optional()
    .describe('Id of an EXISTING webhook of this job (from get_job): keeps its signing secret and headers.'),
  url: z
    .string()
    .url()
    .refine((value) => /^https?:\/\//iu.test(value), 'http(s) URL expected')
    .describe('Receiving URL (never an internal address: refused when sending).'),
  method: z.enum(['POST', 'PUT']).optional().describe('Default POST.'),
  include_log_tail: z
    .boolean()
    .optional()
    .describe(
      'on_failure only: attach the last 30 lines of the run log. Off by default: a log may hold data.',
    ),
});
const mailShape = z.object({
  type: z.literal('mail'),
  to: z.string().email().describe('Recipient.'),
  subject: z.string().max(255).optional(),
});
const alertShape = z.discriminatedUnion('type', [webhookShape, mailShape]);
type Alert = z.infer<typeof alertShape>;
type Stored = Record<string, unknown> & { type?: string; id?: string; secret?: string; url?: string };
type JobLike = {
  id?: string;
  name?: string;
  project_id?: string;
  notifications?: Partial<Record<Event, Stored[]>>;
};

const SIGNATURE = {
  header: 'X-Graal-Signature: t=<unix seconds>,v1=<lowercase hex HMAC-SHA256(secret, t + "." + raw body)>',
  delivery: 'X-Graal-Delivery: the same id on every retry of one alert (deduplicate on it)',
  retries: 'Up to 3 retries on a 5xx answer, a timeout or a connection error; never on a 4xx.',
};

/** L'URL sans sa requête (souvent un jeton) : seule forme montrée à l'agent et à la notification. */
const bareUrl = (url: unknown) => String(url ?? '').replace(/[?#].*$/u, '');

/** La vue rendue à l'agent : ni secret, ni en-têtes, ni requête d'URL, ni chaîne de connexion. */
function view(notifications: JobLike['notifications']) {
  const out: Partial<Record<Event, Array<Record<string, unknown>>>> = {};
  for (const event of EVENTS) {
    const list = notifications?.[event] ?? [];
    if (list.length === 0) continue;
    out[event] = list.map((item) =>
      item.type === 'webhook'
        ? {
            type: 'webhook',
            id: item.id ?? null,
            url: bareUrl(item.url),
            method: item['method'] ?? 'POST',
            include_log_tail: item['include_log_tail'] === true,
          }
        : item.type === 'mail'
          ? { type: 'mail', to: item['to'], ...(item['subject'] ? { subject: item['subject'] } : {}) }
          : { type: item.type ?? 'unknown', kept: true },
    );
  }
  return out;
}

export const setJobNotifications = defineTool({
  name: 'set_job_notifications',
  title: 'Set the alerts of a job',
  description:
    'REPLACE the alerts of a job (RFC 6902 JSON Patch `add /notifications`): for each of on_start, on_success, ' +
    'on_failure, the full list of webhooks and emails. An omitted event keeps no alert. Keep an existing webhook ' +
    'by passing its `id` (see get_job): it keeps its signing secret and headers. A NEW webhook gets an id and a ' +
    'signing secret returned ONCE, in this result only: hand it to the user. Existing Azure Event Hub alerts are ' +
    'kept as they are. The failure alert links to the run; the end of the log only with include_log_tail.',
  readOnly: false,
  revealsSecret: true,
  inputShape: {
    job_id: id('Job id.'),
    on_start: z.array(alertShape).max(10).optional().describe('Alerts when a run starts.'),
    on_success: z.array(alertShape).max(10).optional().describe('Alerts when a run succeeds.'),
    on_failure: z.array(alertShape).max(10).optional().describe('Alerts when a run fails.'),
  },
  operations: [
    {
      method: 'GET',
      path: '/jobs/{jobId}',
      operationId: 'findJobByJobId',
      when: 'lecture avant patch (garde de projet, alertes en place)',
    },
    { method: 'PATCH', path: '/jobs/{jobId}', operationId: 'updateJob' },
    ...NOTIFY_OPERATIONS,
  ],
  async run(context, args) {
    for (const event of EVENTS) {
      for (const alert of args[event] ?? []) {
        if (alert.type === 'webhook' && alert.include_log_tail && event !== 'on_failure') {
          throw new TypeError(`include_log_tail ne vaut que pour on_failure (reçu sur ${event}).`);
        }
      }
    }
    const path = `/jobs/${encodeURIComponent(args.job_id)}`;
    const { data: before } = await context.api.call<JobLike>({ method: 'GET', path, accept: MEDIA.job });
    if (before?.project_id) assertProjectAllowed(context.tenant, before.project_id);

    // Les webhooks en place, par id : un id inconnu du job vaut un webhook NOUVEAU (l'API en pose un autre).
    const current = new Map<string, Stored>();
    for (const event of EVENTS) {
      for (const item of before?.notifications?.[event] ?? []) {
        if (item.type === 'webhook' && item.id) current.set(item.id, item);
      }
    }
    const toStored = (alert: Alert): Stored => {
      if (alert.type === 'mail')
        return { type: 'mail', to: alert.to, ...(alert.subject ? { subject: alert.subject } : {}) };
      const existing = alert.id ? current.get(alert.id) : undefined;
      const { secret: _secret, ...kept } = existing ?? {};
      return {
        ...kept,
        type: 'webhook',
        url: alert.url,
        method: alert.method ?? 'POST',
        ...(alert.id && existing ? { id: alert.id } : {}),
        include_log_tail: alert.include_log_tail === true,
      };
    };
    const next: Partial<Record<Event, Stored[]>> = {};
    for (const event of EVENTS) {
      const eventHubs = (before?.notifications?.[event] ?? []).filter((item) => item.type === 'eventhub');
      const list = [...(args[event] ?? []).map(toStored), ...eventHubs];
      if (list.length > 0) next[event] = list;
    }

    const patch: JsonPatchOperation[] = [{ op: 'add', path: '/notifications', value: next }];
    const { data } = await context.api.call<JobLike>({
      method: 'PATCH',
      path,
      contentType: JSON_PATCH,
      accept: MEDIA.job,
      body: patch,
    });

    const created: Array<Record<string, unknown>> = [];
    for (const event of EVENTS) {
      for (const item of data?.notifications?.[event] ?? []) {
        if (item.type === 'webhook' && item.id && item.secret) {
          created.push({
            event,
            id: item.id,
            url: bareUrl(item.url),
            // La SECONDE exception au filet anti-secrets (`src/api/redact.ts`), après create_trigger.
            secret: new RevealedSecret(item.secret, 'webhook signing secret, returned on creation only'),
          });
        }
      }
    }

    const counts = EVENTS.map((event) => `${event}: ${(next[event] ?? []).length}`).join(', ');
    const notified = await context.notify({
      icon: 'bell',
      subject: `Alertes du job modifiées : ${data?.name ?? before?.name ?? args.job_id}`,
      body: `Un agent MCP a remplacé les alertes du job ${args.job_id} (${counts}).`,
      vars: {
        action: 'set_job_notifications',
        job_id: args.job_id,
        new_webhooks: String(created.length),
      },
      to: await recipientsFor(context.api, before?.project_id),
    });

    return {
      job_id: args.job_id,
      notifications: view(data?.notifications),
      new_webhooks: created,
      ...(created.length > 0
        ? {
            secret_notice:
              'Each secret is shown ONCE: no tool returns it again. Give it to the user to store in their secret ' +
              'manager; a lost secret means removing the webhook and adding it again (new id, new secret).',
          }
        : {}),
      signature: SIGNATURE,
      ...notification(notified),
      next: 'get_job shows the alerts (never a secret); the Notifications tab of the job in the console lists the latest deliveries.',
    };
  },
});

export const alertWriteTools = [setJobNotifications];
