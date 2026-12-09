// SPDX-License-Identifier: Apache-2.0
import type { Context } from './context.ts';
import { CliError, EXIT } from './errors.ts';

const LOOPBACK = new Set(['localhost', '127.0.0.1', '[::1]']);

/**
 * Une URL que la CLI accepte d'appeler : HTTPS, ou HTTP vers la boucle locale (boucle `dev/`). Ailleurs,
 * HTTP n'est permis que par `GRAAL_CLI_INSECURE_HTTP=1` — réservé aux bancs de test (`scripts/live-proof.sh`),
 * jamais à un poste réel : un jeton y partirait en clair.
 */
export function checkUrl(raw: string, what: string, ctx: Pick<Context, 'env'>): URL {
  let url: URL;
  try {
    url = new URL(raw);
  } catch {
    throw new CliError(EXIT.usage, `${what}: "${raw}" is not a URL.`);
  }
  if (url.username || url.password)
    throw new CliError(EXIT.usage, `${what}: credentials in the URL are refused.`);
  if (url.protocol === 'https:') return url;
  if (
    url.protocol === 'http:' &&
    (LOOPBACK.has(url.hostname) || ctx.env['GRAAL_CLI_INSECURE_HTTP'] === '1')
  ) {
    return url;
  }
  throw new CliError(EXIT.usage, `${what}: only https:// is accepted (http:// on localhost only).`);
}

/**
 * Une chaîne venue du réseau, rendue affichable : sans caractère de contrôle (séquences ANSI, retours à la
 * ligne qui réécriraient le terminal ou fabriqueraient une fausse consigne), bornée à 500 caractères.
 */
export function clean(value: string): string {
  // eslint-disable-next-line no-control-regex -- c'est précisément ce qu'on retire
  return value.replace(/[\u0000-\u001f\u007f-\u009f]/g, ' ').slice(0, 500);
}

export type HttpResponse = { status: number; headers: Headers; text: string; json: unknown };

/** Un appel HTTP borné dans le temps ; toute panne de transport devient « indisponible » (code 8). */
export async function http(
  ctx: Pick<Context, 'fetch'>,
  url: string,
  init: RequestInit & { timeoutMs?: number } = {},
): Promise<HttpResponse> {
  const { timeoutMs = 30_000, ...rest } = init;
  let response: Response;
  try {
    response = await ctx.fetch(url, { ...rest, redirect: 'error', signal: AbortSignal.timeout(timeoutMs) });
  } catch (error) {
    const cause =
      error instanceof Error ? (error.cause instanceof Error ? error.cause.message : error.message) : '';
    throw new CliError(EXIT.unavailable, `cannot reach ${new URL(url).origin}${cause ? ` (${cause})` : ''}.`);
  }
  const text = await response.text();
  let json: unknown;
  if (text) {
    try {
      json = JSON.parse(text);
    } catch {
      json = undefined;
    }
  }
  return { status: response.status, headers: response.headers, text, json };
}

export const str = (value: unknown, key: string): string | undefined => {
  if (typeof value !== 'object' || value === null) return undefined;
  const field = (value as Record<string, unknown>)[key];
  return typeof field === 'string' && field.length > 0 ? field : undefined;
};

export const num = (value: unknown, key: string): number | undefined => {
  if (typeof value !== 'object' || value === null) return undefined;
  const field = (value as Record<string, unknown>)[key];
  return typeof field === 'number' && Number.isFinite(field) ? field : undefined;
};
