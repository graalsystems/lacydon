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
 * Ce que la console déduit de `GET /notifications` et `GET /identities` — les deux seules
 * opérations du contrat qui parlent d'agents. Convention avec le serveur MCP (chantier 15) :
 * une notification d'agent porte `icon: 'agent'` et `vars.actor` (nom de l'identité, ex.
 * `agent-mcp`), `vars.tool` (outil MCP appelé) et `vars.at` (ISO 8601). Tout le reste est
 * optionnel : une notification sans `vars` reste affichée, en ton neutre.
 *
 * Le backend garde 10 notifications par destinataire, en mémoire, dans l'ordre d'arrivée
 * (`NotificationManager`) : on les affiche de la plus récente à la plus ancienne.
 */
const KINDS: NotificationKind[] = ['success', 'failure', 'agent', 'warning'];
const asKind = (value: unknown): NotificationKind =>
  KINDS.find((kind) => kind === value) ?? (value === 'error' ? 'failure' : 'success');
const asTool = (value: unknown): McpTool | undefined => MCP_TOOLS.find((tool) => tool === value);
const str = (value: unknown): string | undefined => (typeof value === 'string' && value ? value : undefined);

/** Clé stable d'une notification (le backend n'en donne pas) : sert au suivi « déjà vue ». */
export function notificationKey(notification: ContractNotification): string {
  return [notification.subject ?? '', notification.body ?? '', str(notification.vars?.['at']) ?? ''].join(
    '|',
  );
}

/** `vars.at` si le serveur l'a posé, sinon la première fois que la console l'a vue. */
const firstSeen = new Map<string, string>();
function observedAt(notification: ContractNotification, key: string, now: Date): string {
  const at = str(notification.vars?.['at']);
  if (at && !Number.isNaN(Date.parse(at))) return at;
  const known = firstSeen.get(key);
  if (known) return known;
  const iso = now.toISOString();
  firstSeen.set(key, iso);
  return iso;
}

export function toAppNotifications(
  notifications: readonly ContractNotification[],
  seen: ReadonlySet<string>,
  now: Date,
): AppNotification[] {
  return [...notifications]
    .map((notification, index) => {
      const key = notificationKey(notification);
      return {
        id: `${index}:${key}`,
        // Le serveur MCP signe ses notifications par `vars.actor_kind: 'agent'` (notify.ts) et garde
        // `icon` pour le résultat : sans ce cas, le badge « Agent » ne s'allumait jamais (démo, acte 7).
        kind: asKind(
          notification.vars?.['kind'] ??
            (notification.vars?.['actor_kind'] === 'agent' ? 'agent' : notification.icon),
        ),
        title: notification.subject ?? '',
        detail: notification.body ?? '',
        at: observedAt(notification, key, now),
        unread: !seen.has(key),
      };
    })
    .reverse();
}

/** Un agent est « en ligne » s'il a agi dans les 15 dernières minutes. */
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

/** Le flux « en direct » du panneau Agents : les notifications d'agent dont l'outil est connu. */
export function toAgentEvents(notifications: readonly ContractNotification[], now: Date): AgentEvent[] {
  const events: AgentEvent[] = [];
  notifications.forEach((notification, index) => {
    const actor = str(notification.vars?.['actor']);
    const tool = asTool(notification.vars?.['tool']);
    if (!actor || !tool) return;
    events.push({
      id: `${index}:${notificationKey(notification)}`,
      agent: actor,
      tool,
      target: str(notification.vars?.['target']) ?? notification.subject ?? '',
      at: observedAt(notification, notificationKey(notification), now),
    });
  });
  return events.reverse();
}

// --- suivi « déjà vues » : par onglet, comme la session ---------------------------------------

const SEEN_KEY = 'graal.notifications.seen';

export function loadSeen(): Set<string> {
  try {
    const raw = window.sessionStorage.getItem(SEEN_KEY);
    const parsed: unknown = raw ? JSON.parse(raw) : [];
    return new Set(
      Array.isArray(parsed) ? parsed.filter((item): item is string => typeof item === 'string') : [],
    );
  } catch {
    return new Set();
  }
}

/**
 * Émis après chaque `saveSeen` : la cloche de la barre supérieure et la page « Activité » (lot L5)
 * marquent « lu » ensemble, sans se connaître (`useSeenNotifications`).
 */
export const SEEN_EVENT = 'graal:notifications-seen';

export function saveSeen(seen: ReadonlySet<string>): void {
  try {
    window.sessionStorage.setItem(SEEN_KEY, JSON.stringify([...seen].slice(-200)));
  } catch {
    // stockage indisponible : les notifications resteront « non lues » au prochain chargement
  }
  window.dispatchEvent(new Event(SEEN_EVENT));
}
