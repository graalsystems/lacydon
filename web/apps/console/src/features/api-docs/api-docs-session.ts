// SPDX-License-Identifier: Apache-2.0
/**
 * The protocol between the console and the documentation page served by graal-api
 * (`backend/app/src/main/resources/api-docs/graal-docs.js`): the page announces that it is ready, the
 * console answers it with the session. Both sides only accept a message from THEIR origin.
 */
export const READY = 'graal.api-docs.ready';
export const SESSION = 'graal.api-docs.session';

export type ApiDocsSessionMessage = {
  type: typeof SESSION;
  token: string;
  tenant: string;
  lang: 'fr' | 'en';
};

/** `GET {apiUrl}/docs`: `/api/v1/docs` by default; a trailing slash of `apiUrl` is not doubled. */
export function apiDocsUrl(apiUrl: string): string {
  return `${apiUrl.replace(/\/+$/, '')}/docs`;
}

export function sessionMessage(token: string, tenant: string, lang: 'fr' | 'en'): ApiDocsSessionMessage {
  return { type: SESSION, token, tenant, lang };
}

/** True for the page's "ready" signal, coming from the same origin as the console. */
export function isReadyMessage(event: Pick<MessageEvent, 'origin' | 'data'>, origin: string): boolean {
  if (event.origin !== origin) return false;
  const data: unknown = event.data;
  return typeof data === 'object' && data !== null && (data as { type?: unknown }).type === READY;
}
