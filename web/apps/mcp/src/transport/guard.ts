// SPDX-License-Identifier: Apache-2.0
import type { IncomingHttpHeaders, IncomingMessage } from 'node:http';
import { hostnameOf, originOf, type ServerConfig } from '../config.ts';

/**
 * HTTP transport guards, applied BEFORE any session opening, any token and any call
 * to `graal-api`:
 *
 * 1. **DNS rebinding** — equivalent of the MCP SDK's `hostHeaderValidation` middleware (the
 *    transport's `enableDnsRebindingProtection` / `allowedHosts` options are deprecated by SDK 1.30.1
 *    in favor of a middleware, and this server has no Express): the NAME carried by `Host` must
 *    be in `allowedHosts`, and an `Origin`, if present, in `allowedOrigins`. Measured by
 *    the review of 2026-09-27 before this fix: `Host: attacker.example` + `Origin:
 *    http://attacker.example` → 200, `list_projects` executed with the agent's token.
 * 2. **Body size** — 413 beyond `maxBodyBytes`, whether announced (`Content-Length`) or observed
 *    while reading (`chunked` body). Nothing is held in memory beyond the limit.
 */

export type Refusal = { status: 403; reason: 'host' | 'origin'; message: string; value: string };

/** First value of a header (Node joins the duplicates of some headers, not of all). */
function single(value: string | string[] | undefined): string | undefined {
  return Array.isArray(value) ? value[0] : value;
}

/** `undefined`: the request can continue. Otherwise, the refusal to return as is. */
export function checkHostAndOrigin(config: ServerConfig, headers: IncomingHttpHeaders): Refusal | undefined {
  return checkHost(config, headers) ?? checkOrigin(headers.origin, config.allowedOrigins);
}

/** `Host` guard only: the OAuth discovery routes (public, without effect) keep it, not the `Origin` one. */
export function checkHost(config: ServerConfig, headers: IncomingHttpHeaders): Refusal | undefined {
  const host = single(headers.host) ?? '';
  const hostname = hostnameOf(host);
  if (!hostname || !config.allowedHosts.includes(hostname)) {
    return {
      status: 403,
      reason: 'host',
      value: host,
      message:
        `Host refused: "${host || '(absent)'}". This MCP server only answers to declared names ` +
        '(GRAAL_MCP_ALLOWED_HOSTS) — protection against DNS rebinding.',
    };
  }

  return undefined;
}

/** `Origin` guard: if present, it must be in `allowed`. `null` and non-http(s) schemes are refused. */
export function checkOrigin(
  rawOrigin: string | string[] | undefined,
  allowed: readonly string[],
): Refusal | undefined {
  const origin = single(rawOrigin);
  if (origin !== undefined) {
    const canonical = originOf(origin);
    if (!canonical || !allowed.includes(canonical)) {
      return {
        status: 403,
        reason: 'origin',
        value: origin,
        message:
          `Origin refused: "${origin}". A web page does not drive this MCP server without being ` +
          'declared (GRAAL_MCP_ALLOWED_ORIGINS) — protection against DNS rebinding.',
      };
    }
  }
  return undefined;
}

/** The body exceeds the limit: 413. */
export class BodyTooLarge extends Error {
  readonly limit: number;
  constructor(limit: number, announced?: number) {
    super(
      `Request body too large: ${announced === undefined ? 'more than' : `${announced} bytes announced, limit`} ` +
        `${limit} bytes (GRAAL_MCP_MAX_BODY_BYTES).`,
    );
    this.name = 'BodyTooLarge';
    this.limit = limit;
  }
}

/** The body is not JSON: JSON-RPC parse error (-32700), 400. */
export class BodyNotJson extends Error {
  constructor() {
    super('Unreadable request body: JSON expected (JSON-RPC 2.0).');
    this.name = 'BodyNotJson';
  }
}

/**
 * Reads and parses the JSON body, never keeping more than `limit` bytes.
 *
 * With listeners and not with `for await`: leaving a `for await` loop over the request
 * DESTROYS it, socket included, and the 413 would never go out. Here, reading stops buffering
 * on overflow; the caller answers 413 with `Connection: close`.
 */
export function readJsonBody(req: IncomingMessage, limit: number): Promise<unknown> {
  const announced = Number(req.headers['content-length']);
  if (Number.isFinite(announced) && announced > limit) {
    return Promise.reject(new BodyTooLarge(limit, announced));
  }

  return new Promise((resolve, reject) => {
    const chunks: Buffer[] = [];
    let size = 0;
    let settled = false;

    const settle = (error: Error | undefined, value?: unknown) => {
      if (settled) return;
      settled = true;
      req.off('data', onData);
      req.off('end', onEnd);
      req.off('error', onError);
      if (error) reject(error);
      else resolve(value);
    };

    const onData = (chunk: Buffer) => {
      size += chunk.length;
      if (size > limit) {
        chunks.length = 0;
        settle(new BodyTooLarge(limit));
        return;
      }
      chunks.push(chunk);
    };
    const onEnd = () => {
      const text = Buffer.concat(chunks).toString('utf8');
      if (!text) {
        settle(undefined, undefined);
        return;
      }
      try {
        settle(undefined, JSON.parse(text) as unknown);
      } catch {
        settle(new BodyNotJson());
      }
    };
    const onError = (error: Error) => settle(error);

    req.on('data', onData);
    req.on('end', onEnd);
    req.on('error', onError);
  });
}
