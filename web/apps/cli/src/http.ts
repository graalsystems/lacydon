// SPDX-License-Identifier: Apache-2.0
import type { Context } from './context.ts';
import { CliError, EXIT } from './errors.ts';

const LOOPBACK = new Set(['localhost', '127.0.0.1', '[::1]']);

/**
 * A URL the CLI accepts to call: HTTPS, or HTTP to loopback (`dev/` loop). Elsewhere,
 * HTTP is only allowed by `GRAAL_CLI_INSECURE_HTTP=1` — reserved to test benches (`scripts/live-proof.sh`),
 * never on a real workstation: a token would go out in clear text there.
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
 * A string coming from the network, made displayable: without control characters (ANSI sequences, line
 * breaks that would rewrite the terminal or forge a fake instruction), bounded to 500 characters.
 */
export function clean(value: string): string {
  // eslint-disable-next-line no-control-regex -- this is precisely what we remove
  return value.replace(/[\u0000-\u001f\u007f-\u009f]/g, ' ').slice(0, 500);
}

export type HttpResponse = { status: number; headers: Headers; text: string; json: unknown };

/** A time-bounded HTTP call; any transport failure becomes "unavailable" (code 8). */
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
