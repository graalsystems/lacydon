// SPDX-License-Identifier: Apache-2.0
import { MEDIA } from './api/media.ts';
import type { GraalApiClient } from './api/client.ts';
import type { NotifyInput, NotifyResult } from './tools/types.ts';

/**
 * Notification « Agent » poussée dans la console à chaque action d'écriture.
 *
 * C'est une exigence du plan (P9, section « 7. MCP et démo ») et le moment « wow » de l'acte 7 :
 * le badge s'allume pendant que l'agent parle. Techniquement : `POST /notifications`
 * (`sendNotification`), schéma `Notification1`.
 *
 * Ce que le vrai `graal-api` a appris à ce module le 2026-09-25 (`NotificationManager`,
 * `NotificationHandler`, mesuré contre `localhost:8080`) :
 * - `to` est l'identifiant **interne** d'un utilisateur : le backend range la notification sous
 *   cette clé et `GET /notifications` ne rend que celles de l'utilisateur connecté (un jeton
 *   machine y reçoit 400 `UNAUTHORIZED`). Envoyer `to: <tenant>`, comme avant, ne faisait
 *   rien d'autre que remplir une case que personne ne lit. D'où `recipientsFor` : le
 *   **propriétaire du projet touché** (c'est lui qui regarde la console pendant l'acte 7), plus
 *   `GRAAL_MCP_NOTIFY_TO` ;
 * - `vars` est un **objet** (arbitrage 4 du S3 dans `merged.yaml`) : une chaîne JSON, comme
 *   l'envoyait la première version, répond 400 ;
 * - la route répond 200 là où le contrat dit 201 — sans conséquence ici.
 *
 * Une notification qui échoue **ne fait pas échouer l'action** — elle serait pire que le mal ;
 * le résultat de l'outil porte alors `notified: false` et la raison.
 */
export const AGENT_ACTOR = 'agent-mcp';

/**
 * Destinataires d'une notification : le propriétaire du projet (`GET /projects/{id}`, champ
 * `owner`) et les identifiants configurés. Sans projet (téléversement de code), le projet de la
 * configuration (`GRAAL_MCP_PROJECT_ID`) fait foi, sinon seuls les identifiants configurés restent.
 * Un projet illisible ne bloque rien : on notifie qui l'on peut.
 */
export async function recipientsFor(api: GraalApiClient, projectId: string | undefined): Promise<string[]> {
  const configured = api.tenant.notifyTo ?? [];
  const project = projectId ?? api.tenant.projectId;
  if (!project) return [...new Set(configured)];
  try {
    const { data } = await api.call<{ owner?: string | null }>({
      method: 'GET',
      path: `/projects/${encodeURIComponent(project)}`,
      accept: MEDIA.project,
    });
    return [...new Set([...(data?.owner ? [data.owner] : []), ...configured])];
  } catch {
    return [...new Set(configured)];
  }
}

export function createNotifier(api: GraalApiClient, enabled: boolean) {
  return async function notify(input: NotifyInput): Promise<NotifyResult> {
    if (!enabled) {
      return { delivered: false, recipients: [], reason: 'notifications désactivées (GRAAL_MCP_NOTIFY=0)' };
    }
    if (input.to.length === 0) {
      return {
        delivered: false,
        recipients: [],
        reason:
          "aucun destinataire : le projet n'a pas de propriétaire lisible et GRAAL_MCP_NOTIFY_TO est vide",
      };
    }
    const failures: string[] = [];
    for (const to of input.to) {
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
            vars: { ...input.vars, actor: AGENT_ACTOR, actor_kind: 'agent', channel: 'mcp' },
          },
        });
      } catch (error) {
        failures.push(`${to} : ${error instanceof Error ? error.message : String(error)}`);
      }
    }
    return failures.length === 0
      ? { delivered: true, recipients: input.to }
      : { delivered: false, recipients: input.to, reason: failures.join(' ; ') };
  };
}
