// SPDX-License-Identifier: Apache-2.0
import type { ContractIdentity, ContractNotification } from '@/api/contract';
import {
  MCP_TOOLS,
  type AgentConnection,
  type AgentEvent,
  type AppNotification,
  type McpTool,
  type NotificationKind,
} from '@/components/shell/types';

/**
 * What the console derives from `GET /notifications` and `GET /identities` — the only two
 * operations of the contract that talk about agents. Convention with the MCP server (workstream 15):
 * an agent notification carries `icon: 'agent'` and `vars.actor` (identity name, e.g.
 * `agent-mcp`), `vars.tool` (MCP tool called) and `vars.at` (ISO 8601). Everything else is
 * optional: a notification without `vars` is still shown, in a neutral tone.
 *
 * The backend keeps the last 100 notifications of a recipient and returns them oldest first: they are
 * shown from the most recent to the oldest.
 */
const KINDS: NotificationKind[] = ['success', 'failure', 'agent', 'warning', 'info'];
/** A run that failed says `failed`. An icon nobody knows, or none, says nothing of a result. */
const asKind = (value: unknown): NotificationKind =>
  KINDS.find((kind) => kind === value) ?? (value === 'failed' || value === 'error' ? 'failure' : 'info');
const asTool = (value: unknown): McpTool | undefined => MCP_TOOLS.find((tool) => tool === value);
const str = (value: unknown): string | undefined => (typeof value === 'string' && value ? value : undefined);

/**
 * The link of a notification, if it stays inside the organization once `/<tenant>` is put before it.
 * Same rule as the server: a row may come from anywhere.
 */
export function consolePath(link: unknown): string | undefined {
  if (typeof link !== 'string' || link.length > 500 || !link.startsWith('/') || link.startsWith('//'))
    return undefined;
  // eslint-disable-next-line no-control-regex -- control characters are what is refused
  if (/[\\\u0000-\u001f\u007f-\u009f]/u.test(link)) return undefined;
  const path = link.split(/[?#]/u, 1)[0] ?? '';
  return path.split('/').some((segment) => /^(\.|%2e){1,2}$/iu.test(segment)) ? undefined : link;
}

/** What two messages that look alike differ by: the first time the console saw one is kept under it. */
export function notificationKey(notification: ContractNotification): string {
  const at = str(notification.created) ?? str(notification.vars?.['at']) ?? '';
  return [notification.subject ?? '', notification.body ?? '', at].join('|');
}

/** `created`, else the `vars.at` of the sender, else the first time the console saw it. */
const firstSeen = new Map<string, string>();
function observedAt(notification: ContractNotification, key: string, now: Date): string {
  const at = [notification.created, notification.vars?.['at']]
    .map(str)
    .find((value) => value && !Number.isNaN(Date.parse(value)));
  if (at) return at;
  const known = firstSeen.get(key);
  if (known) return known;
  const iso = now.toISOString();
  firstSeen.set(key, iso);
  return iso;
}

const idOf = (notification: ContractNotification): number | undefined =>
  Number.isSafeInteger(notification.id) ? notification.id : undefined;

/**
 * The identity of a row: the `id` of the server, which stays when older rows leave the inbox. An API
 * being updated may not send it yet: then the place in the list and the text stand in.
 */
const rowId = (notification: ContractNotification, index: number): string =>
  idOf(notification)?.toString() ?? `${index}:${notificationKey(notification)}`;

export function toAppNotifications(
  notifications: readonly ContractNotification[],
  now: Date,
  readUpTo?: number,
): AppNotification[] {
  return [...notifications]
    .map((notification, index) => {
      const key = notificationKey(notification);
      const link = consolePath(notification.link);
      const id = idOf(notification);
      const tenantId = str(notification.tenant_id);
      const { sender } = notification;
      return {
        id: rowId(notification, index),
        // The MCP server signs its notifications with `vars.actor_kind: 'agent'` (notify.ts) and keeps
        // `icon` for the result: without this case, the "Agent" badge never lit up (demo, act 7).
        kind: asKind(
          notification.vars?.['kind'] ??
            (notification.vars?.['actor_kind'] === 'agent' ? 'agent' : notification.icon),
        ),
        title: notification.subject ?? '',
        detail: notification.body ?? '',
        at: observedAt(notification, key, now),
        unread: !(id !== undefined && readUpTo !== undefined && id <= readUpTo),
        ...(link ? { link } : {}),
        ...(tenantId ? { tenantId } : {}),
        // Never read in `vars`, which the sender writes.
        ...(sender
          ? {
              sender: {
                name: str(sender.name) ?? str(sender.id) ?? '?',
                application: sender.type !== 'user',
              },
            }
          : {}),
      };
    })
    .reverse();
}

/** An agent is "online" if it has acted in the last 15 minutes. */
export const AGENT_ONLINE_MS = 15 * 60_000;

export function toAgentConnections(
  identities: readonly ContractIdentity[],
  notifications: readonly ContractNotification[],
  now: Date,
): AgentConnection[] {
  const lastActed = new Map<string, string>();
  for (const notification of notifications) {
    const actor = str(notification.vars?.['actor']);
    if (!actor) continue;
    const at = observedAt(notification, notificationKey(notification), now);
    const previous = lastActed.get(actor);
    if (!previous || at > previous) lastActed.set(actor, at);
  }
  return identities
    .filter((identity): identity is ContractIdentity & { id: string; name: string } =>
      Boolean(identity.id && identity.name),
    )
    .map((identity) => {
      const lastSeenAt =
        lastActed.get(identity.name) ?? identity.updated ?? identity.created ?? now.toISOString();
      return {
        id: identity.id,
        name: identity.name,
        client: 'mcp',
        owner: identity.description ?? '',
        tokenHint: `${identity.id.slice(0, 4)}…${identity.id.slice(-4)}`,
        scopes: ['read', 'write'],
        lastSeenAt,
        online: now.getTime() - Date.parse(lastSeenAt) < AGENT_ONLINE_MS,
      };
    });
}

/** The "live" feed of the Agents panel: the agent notifications whose tool is known. */
export function toAgentEvents(notifications: readonly ContractNotification[], now: Date): AgentEvent[] {
  const events: AgentEvent[] = [];
  notifications.forEach((notification, index) => {
    const actor = str(notification.vars?.['actor']);
    const tool = asTool(notification.vars?.['tool']);
    if (!actor || !tool) return;
    events.push({
      id: rowId(notification, index),
      agent: actor,
      tool,
      target: str(notification.vars?.['target']) ?? notification.subject ?? '',
      at: observedAt(notification, notificationKey(notification), now),
    });
  });
  return events.reverse();
}

// --- what was read -----------------------------------------------------------------------------

// "Mark all as read" keeps one number: the highest `id` read. The ids grow with each writing, so no
// clock plays a part. It is kept per inbox, whatever the organization on screen. No text is stored.

/**
 * Emitted after each mark: the bell of the top bar and the "Activity" page (lot L5) follow each
 * other without knowing each other (`useSeenNotifications`).
 */
export const READ_EVENT = 'graal:notifications-read';

export const readUpToKey = (inbox: string): string => `graal.notifications.readUpTo/${inbox}`;

/** The marks the storage refused: they hold until the page is reloaded. */
const unsaved = new Map<string, number>();

export function loadReadUpTo(key: string): number | undefined {
  let stored: number | undefined;
  try {
    const value = Number(window.localStorage.getItem(key) ?? undefined);
    if (Number.isSafeInteger(value)) stored = value;
  } catch {
    // storage refused: only what this page holds
  }
  const held = unsaved.get(key);
  return held === undefined ? stored : Math.max(held, stored ?? held);
}

/** Moves the mark to the highest `id` of the feed, never back. */
export function saveReadUpTo(key: string, feed: readonly ContractNotification[]): void {
  const highest = feed.reduce((max, notification) => Math.max(max, idOf(notification) ?? max), -Infinity);
  if (highest <= (loadReadUpTo(key) ?? -Infinity)) return;
  try {
    window.localStorage.setItem(key, String(highest));
    unsaved.delete(key);
  } catch {
    unsaved.set(key, highest);
  }
  window.dispatchEvent(new Event(READ_EVENT));
}
