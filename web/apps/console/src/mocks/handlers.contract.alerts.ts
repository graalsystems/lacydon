// SPDX-License-Identifier: Apache-2.0
import { MOCK_JOB_ID } from './social-db';

/**
 * Contract test cases for a job's alerts (workstream P2, 2026-10-19): adding a webhook
 * (response validated against `Job` / `WebHookNotification`, `secret` included), `ai` type as 501,
 * last deliveries (`NotificationDelivery`).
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
      name: 'A add a signed webhook and an email',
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
      name: 'A ai notification refused (501)',
      method: 'PATCH',
      path: `/jobs/${MOCK_JOB_ID}`,
      body: [
        { op: 'add', path: '/notifications', value: { on_failure: [{ type: 'ai', key: 'dummy-key' }] } },
      ],
      contentType: PATCH_TYPE,
      status: 501,
    },
    {
      name: 'A latest deliveries of a job',
      method: 'GET',
      path: `/jobs/${MOCK_JOB_ID}/notification-deliveries`,
      accept: 'application/json',
      status: 200,
    },
    {
      name: 'A latest deliveries of an unknown job',
      method: 'GET',
      path: '/jobs/job_unknown/notification-deliveries',
      accept: 'application/json',
      status: 404,
    },
  ];
}
