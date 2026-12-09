// SPDX-License-Identifier: Apache-2.0
import { MOCK_JOB_ID } from './social-db';

/**
 * Cas du test de contrat pour les alertes d'un job (chantier P2, 2026-10-19) : ajout d'un webhook
 * (réponse validée contre `Job` / `WebHookNotification`, `secret` compris), type `ai` en 501,
 * derniers envois (`NotificationDelivery`).
 */
export type AlertsCase = {
  name: string;
  method: 'GET' | 'PATCH';
  path: string;
  body?: unknown;
  contentType?: string;
  accept?: string;
  status: number;
};

const PATCH_TYPE = 'application/json-patch+json;charset=UTF-8';

export function alertsCases(): AlertsCase[] {
  return [
    {
      name: 'A ajouter un webhook signé et un courriel',
      method: 'PATCH',
      path: `/jobs/${MOCK_JOB_ID}`,
      body: [
        {
          op: 'add',
          path: '/notifications',
          value: {
            on_failure: [
              {
                type: 'webhook',
                url: 'https://hooks.example.com/graal',
                method: 'POST',
                include_log_tail: true,
              },
              { type: 'mail', to: 'ops@example.com' },
            ],
          },
        },
      ],
      contentType: PATCH_TYPE,
      status: 200,
    },
    {
      name: 'A notification ai refusée (501)',
      method: 'PATCH',
      path: `/jobs/${MOCK_JOB_ID}`,
      body: [
        { op: 'add', path: '/notifications', value: { on_failure: [{ type: 'ai', key: 'cle-factice' }] } },
      ],
      contentType: PATCH_TYPE,
      status: 501,
    },
    {
      name: 'A derniers envois d’un job',
      method: 'GET',
      path: `/jobs/${MOCK_JOB_ID}/notification-deliveries`,
      accept: 'application/json',
      status: 200,
    },
    {
      name: 'A derniers envois d’un job inconnu',
      method: 'GET',
      path: '/jobs/job_inconnu/notification-deliveries',
      accept: 'application/json',
      status: 404,
    },
  ];
}
