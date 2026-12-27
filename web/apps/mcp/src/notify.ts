// SPDX-License-Identifier: Apache-2.0
import { MEDIA } from './api/media.ts';
import type { GraalApiClient } from './api/client.ts';
import type { NotifyInput, NotifyResult, Recipients } from './tools/types.ts';

/**
 * "Agent" notification pushed to the console on each write action.
 *
 * It is a requirement of the plan (P9, section "7. MCP and demo") and the "wow" moment of act 7:
 * the badge lights up while the agent is talking. Technically: `POST /notifications`
 * (`sendNotification`), `Notification1` schema.
 *
 * What the real `graal-api` taught this module on 2026-09-25 (`NotificationManager`,
 * `NotificationHandler`, measured against `localhost:8080`):
 * - `to` is the **internal** identifier of a user: the backend files the notification under
 *   that key and `GET /notifications` returns only those of the signed-in user (a machine
 *   token gets 400 `UNAUTHORIZED` there). Sending `to: <tenant>`, as before, did nothing
 *   but fill a box that nobody reads. Hence `recipientsFor`: the
 *   **owner of the project concerned** (it is they who watch the console during act 7), plus
 *   `GRAAL_MCP_NOTIFY_TO`;
 * - `vars.project_id` is what gives the right to send: a caller who changes or runs something in that project tells
 *   the people who read it. Without a project, or for somebody who does not read it, only a caller who administers
 *   the tenant is accepted;
 * - `vars` is an **object** (decision 4 of S3 in `merged.yaml`): a JSON string, as the
 *   first version sent it, gets a 400;
 * - the route answers 200 where the contract says 201 — of no consequence here.
 *
 * A notification that fails **does not make the action fail** — the cure would be worse than the
 * disease; the tool result then carries `notified: false` and the reason.
 */
export const AGENT_ACTOR = 'agent-mcp';

/**
 * Recipients of a notification: the project owner (`GET /projects/{id}`, `owner`
 * field) and the configured identifiers. Without a project (code upload), the project of the
 * configuration (`GRAAL_MCP_PROJECT_ID`) is authoritative, otherwise only the configured identifiers
 * remain. An unreadable project blocks nothing: we notify whom we can.
 */
export async function recipientsFor(api: GraalApiClient, projectId: string | undefined): Promise<Recipients> {
  const configured = api.tenant.notifyTo ?? [];
  const project = projectId ?? api.tenant.projectId;
  if (!project) return { users: [...new Set(configured)] };
  try {
    const { data } = await api.call<{ owner?: string | null }>({
      method: 'GET',
      path: `/projects/${encodeURIComponent(project)}`,
      accept: MEDIA.project,
    });
    return {
      users: [...new Set([...(data?.owner ? [data.owner] : []), ...configured])],
      projectId: project,
    };
  } catch {
    return { users: [...new Set(configured)], projectId: project };
  }
}

export function createNotifier(api: GraalApiClient, enabled: boolean) {
  return async function notify(input: NotifyInput): Promise<NotifyResult> {
    if (!enabled) {
      return { delivered: false, recipients: [], reason: 'notifications disabled (GRAAL_MCP_NOTIFY=0)' };
    }
    const { users, projectId } = input.to;
    if (users.length === 0) {
      return {
        delivered: false,
        recipients: [],
        reason: 'no recipient: the project has no readable owner and GRAAL_MCP_NOTIFY_TO is empty',
      };
    }
    const failures: string[] = [];
    for (const to of users) {
      try {
        await api.call({
          method: 'POST',
          path: '/notifications',
          contentType: MEDIA.notification,
          accept: MEDIA.notification,
          body: {
            icon: input.icon,
            to,
            subject: input.subject,
            body: input.body,
            vars: {
              ...input.vars,
              ...(projectId ? { project_id: projectId } : {}),
              actor: AGENT_ACTOR,
              actor_kind: 'agent',
              channel: 'mcp',
            },
          },
        });
      } catch (error) {
        failures.push(`${to} : ${error instanceof Error ? error.message : String(error)}`);
      }
    }
    return failures.length === 0
      ? { delivered: true, recipients: users }
      : { delivered: false, recipients: users, reason: failures.join(' ; ') };
  };
}
