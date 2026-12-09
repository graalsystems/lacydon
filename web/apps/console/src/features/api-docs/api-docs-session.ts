// SPDX-License-Identifier: Apache-2.0
/**
 * Le protocole entre la console et la page de documentation servie par graal-api
 * (`backend/app/src/main/resources/api-docs/graal-docs.js`) : la page annonce qu'elle est prête, la
 * console lui répond avec la session. Les deux côtés n'acceptent qu'un message de LEUR origine.
 */
export const READY = 'graal.api-docs.ready';
export const SESSION = 'graal.api-docs.session';

export type ApiDocsSessionMessage = {
  type: typeof SESSION;
  token: string;
  tenant: string;
  lang: 'fr' | 'en';
};

/** `GET {apiUrl}/docs` : `/api/v1/docs` par défaut ; une barre finale de `apiUrl` n'est pas doublée. */
export function apiDocsUrl(apiUrl: string): string {
  return `${apiUrl.replace(/\/+$/, '')}/docs`;
}

export function sessionMessage(token: string, tenant: string, lang: 'fr' | 'en'): ApiDocsSessionMessage {
  return { type: SESSION, token, tenant, lang };
}

/** Vrai pour le signal « prête » de la page, venu de la même origine que la console. */
export function isReadyMessage(event: Pick<MessageEvent, 'origin' | 'data'>, origin: string): boolean {
  if (event.origin !== origin) return false;
  const data: unknown = event.data;
  return typeof data === 'object' && data !== null && (data as { type?: unknown }).type === READY;
}
