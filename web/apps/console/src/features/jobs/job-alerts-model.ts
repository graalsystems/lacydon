// SPDX-License-Identifier: Apache-2.0
import type { TFunction } from 'i18next';
import { z } from 'zod';
import type { FieldSpec, FormValues } from '@/components/patterns';
import {
  NOTIFICATION_EVENTS,
  type ContractAlertNotification,
  type ContractAlertNotifications,
  type ContractWebhookNotification,
  type NotificationEvent,
} from '@/api/contract';

/**
 * Modèle de l'onglet Alertes d'un job (chantier P2, 2026-10-19), sans React : aplatir les
 * notifications en lignes, en ajouter, en retirer, repérer les secrets rendus UNE fois. Toute
 * écriture repart d'une copie SANS `secret` : un secret ne se renvoie jamais au serveur.
 */
export type AlertRow = {
  key: string;
  event: NotificationEvent;
  index: number;
  notification: ContractAlertNotification;
};

export type RevealedSecret = { id: string; event: NotificationEvent; url: string; secret: string };

export const isWebhook = (
  notification: ContractAlertNotification,
): notification is ContractWebhookNotification => notification.type === 'webhook';

/** Une copie sans secret (champ rendu une fois, jamais réécrit). */
export function withoutSecret(notification: ContractAlertNotification): ContractAlertNotification {
  const { secret: _secret, ...rest } = notification as ContractWebhookNotification;
  return rest as ContractAlertNotification;
}

/** Une copie des trois listes, sans aucun secret ; les listes vides disparaissent. */
export function cleanNotifications(
  notifications: ContractAlertNotifications | undefined,
): ContractAlertNotifications {
  const out: ContractAlertNotifications = {};
  for (const event of NOTIFICATION_EVENTS) {
    const list = notifications?.[event] ?? [];
    if (list.length > 0) out[event] = list.map(withoutSecret);
  }
  return out;
}

export function alertRows(notifications: ContractAlertNotifications | undefined): AlertRow[] {
  return NOTIFICATION_EVENTS.flatMap((event) =>
    (notifications?.[event] ?? []).map((notification, index) => ({
      key: `${event}:${index}:${(notification as { id?: string }).id ?? ''}`,
      event,
      index,
      notification,
    })),
  );
}

export function withAdded(
  notifications: ContractAlertNotifications | undefined,
  event: NotificationEvent,
  notification: ContractAlertNotification,
): ContractAlertNotifications {
  const next = cleanNotifications(notifications);
  next[event] = [...(next[event] ?? []), withoutSecret(notification)];
  return next;
}

export function withRemoved(
  notifications: ContractAlertNotifications | undefined,
  event: NotificationEvent,
  index: number,
): ContractAlertNotifications {
  const next = cleanNotifications(notifications);
  const list = (next[event] ?? []).filter((_, position) => position !== index);
  if (list.length > 0) next[event] = list;
  else delete next[event];
  return next;
}

/** Les secrets que la réponse d'une écriture vient de rendre (webhooks nouveaux seulement). */
export function revealedSecrets(notifications: ContractAlertNotifications | undefined): RevealedSecret[] {
  return alertRows(notifications).flatMap(({ event, notification }) =>
    isWebhook(notification) && notification.id && notification.secret
      ? [{ id: notification.id, event, url: notification.url ?? '', secret: notification.secret }]
      : [],
  );
}

/** Ce que l'alerte vise, affichable : l'URL d'un webhook SANS sa requête (souvent un jeton), le destinataire d'un courriel. */
export function alertTarget(notification: ContractAlertNotification): string {
  if (isWebhook(notification)) {
    const url = notification.url ?? '';
    const cut = url.search(/[?#]/u);
    return cut >= 0 ? url.slice(0, cut) : url;
  }
  if (notification.type === 'mail') return String((notification as { to?: string }).to ?? '');
  return '';
}

export const ALERT_TYPES = ['webhook', 'mail'] as const;
export const WEBHOOK_METHODS = ['POST', 'PUT'] as const;

/** Le formulaire d'une alerte (événement, webhook ou courriel), partagé avec l'éditeur de workflow. */
export const alertFields = (t: TFunction): FieldSpec[] => [
  {
    name: 'event',
    kind: 'select',
    label: t('alerts.fields.event'),
    required: true,
    options: (['on_start', 'on_success', 'on_failure'] as const).map((event) => ({
      value: event,
      label: t(`alerts.events.${event}`),
    })),
  },
  {
    name: 'type',
    kind: 'select',
    label: t('alerts.fields.type'),
    required: true,
    options: ALERT_TYPES.map((type) => ({ value: type, label: t(`alerts.types.${type}`) })),
  },
  {
    name: 'url',
    kind: 'text',
    label: t('alerts.fields.url'),
    description: t('alerts.fields.urlHelp'),
    placeholder: 'https://hooks.example.com/graal',
    required: true,
    wide: true,
    visibleWhen: (values) => values['type'] === 'webhook',
  },
  {
    name: 'method',
    kind: 'select',
    label: t('alerts.fields.method'),
    options: WEBHOOK_METHODS.map((method) => ({ value: method, label: method })),
    visibleWhen: (values) => values['type'] === 'webhook',
  },
  {
    name: 'includeLogTail',
    kind: 'switch',
    label: t('alerts.fields.includeLogTail'),
    description: t('alerts.fields.includeLogTailHelp'),
    wide: true,
    visibleWhen: (values) => values['type'] === 'webhook' && values['event'] === 'on_failure',
  },
  {
    name: 'to',
    kind: 'text',
    label: t('alerts.fields.to'),
    placeholder: 'ops@example.com',
    required: true,
    visibleWhen: (values) => values['type'] === 'mail',
  },
  {
    name: 'subject',
    kind: 'text',
    label: t('alerts.fields.subject'),
    visibleWhen: (values) => values['type'] === 'mail',
  },
];

export const alertDefaults = (): FormValues => ({
  event: 'on_failure',
  type: 'webhook',
  url: '',
  method: 'POST',
  includeLogTail: false,
  to: '',
  subject: '',
});

const text = (value: unknown) => (typeof value === 'string' ? value.trim() : '');
const HTTP_URL = /^https?:\/\/[^\s/?#]+/iu;
const EMAIL = /^[^\s@]+@[^\s@]+\.[^\s@]+$/u;

export const alertSchema = (t: TFunction) =>
  z.custom<FormValues>().superRefine((values, context) => {
    const issue = (path: string, message: string) =>
      context.addIssue({ code: 'custom', path: [path], message });
    if (values['type'] === 'webhook' && !HTTP_URL.test(text(values['url'])))
      issue('url', t('alerts.errors.url'));
    if (values['type'] === 'mail' && !EMAIL.test(text(values['to']))) issue('to', t('alerts.errors.to'));
  });

/** Valeurs du formulaire → l'alerte à ajouter et sa liste. */
export function toAlert(values: FormValues): {
  event: NotificationEvent;
  notification: ContractAlertNotification;
} {
  const event = (NOTIFICATION_EVENTS as readonly string[]).includes(String(values['event']))
    ? (values['event'] as NotificationEvent)
    : 'on_failure';
  if (values['type'] === 'mail') {
    const subject = text(values['subject']);
    return { event, notification: { type: 'mail', to: text(values['to']), ...(subject ? { subject } : {}) } };
  }
  return {
    event,
    notification: {
      type: 'webhook',
      url: text(values['url']),
      method: String(values['method'] ?? 'POST'),
      // La fin du journal ne part qu'avec l'alerte d'ÉCHEC d'un job : ailleurs, l'option n'a pas de sens.
      ...(event === 'on_failure' && values['includeLogTail'] === true ? { include_log_tail: true } : {}),
    },
  };
}

/** `t=<epoch>,v1=<hex>` : l'exemple de vérification côté destinataire (aucun secret dedans). */
export const VERIFY_SNIPPET = [
  '# X-Graal-Signature: t=<epoch>,v1=<hex>',
  'import hashlib, hmac, time',
  '',
  'def verify(secret: str, header: str, body: bytes, tolerance=300) -> bool:',
  "    parts = dict(item.split('=', 1) for item in header.split(','))",
  "    t, v1 = parts['t'], parts['v1']",
  '    if abs(time.time() - int(t)) > tolerance:',
  '        return False',
  "    expected = hmac.new(secret.encode(), t.encode() + b'.' + body, hashlib.sha256).hexdigest()",
  '    return hmac.compare_digest(expected, v1)',
].join('\n');
