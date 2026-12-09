// SPDX-License-Identifier: Apache-2.0
import type { IncomingHttpHeaders, IncomingMessage } from 'node:http';
import { hostnameOf, originOf, type ServerConfig } from '../config.ts';

/**
 * Gardes du transport HTTP, appliquées AVANT toute ouverture de session, tout jeton et tout appel
 * à `graal-api` :
 *
 * 1. **DNS rebinding** — équivalent du middleware `hostHeaderValidation` du SDK MCP (les options
 *    `enableDnsRebindingProtection` / `allowedHosts` du transport sont dépréciées par le SDK 1.30.1
 *    au profit d'un middleware, et ce serveur n'a pas d'Express) : le NOM porté par `Host` doit
 *    être dans `allowedHosts`, et un `Origin`, s'il est présent, dans `allowedOrigins`. Mesuré par
 *    la revue du 2026-09-27 avant ce correctif : `Host: attaquant.example` + `Origin:
 *    http://attaquant.example` → 200, `list_projects` exécuté avec le jeton de l'agent.
 * 2. **Taille du corps** — 413 au-delà de `maxBodyBytes`, annoncé (`Content-Length`) ou constaté
 *    en cours de lecture (corps `chunked`). Rien n'est mis en mémoire au-delà de la limite.
 */

export type Refusal = { status: 403; reason: 'host' | 'origin'; message: string; value: string };

/** Première valeur d'un en-tête (Node joint les doublons de certains en-têtes, pas de tous). */
function single(value: string | string[] | undefined): string | undefined {
  return Array.isArray(value) ? value[0] : value;
}

/** `undefined` : la requête peut continuer. Sinon, le refus à rendre tel quel. */
export function checkHostAndOrigin(config: ServerConfig, headers: IncomingHttpHeaders): Refusal | undefined {
  return checkHost(config, headers) ?? checkOrigin(headers.origin, config.allowedOrigins);
}

/** Garde `Host` seule : les routes de découverte OAuth (publiques, sans effet) la gardent, pas l'`Origin`. */
export function checkHost(config: ServerConfig, headers: IncomingHttpHeaders): Refusal | undefined {
  const host = single(headers.host) ?? '';
  const hostname = hostnameOf(host);
  if (!hostname || !config.allowedHosts.includes(hostname)) {
    return {
      status: 403,
      reason: 'host',
      value: host,
      message:
        `Hôte refusé : « ${host || '(absent)'} ». Ce serveur MCP ne répond qu'aux noms déclarés ` +
        '(GRAAL_MCP_ALLOWED_HOSTS) — protection contre le DNS rebinding.',
    };
  }

  return undefined;
}

/** Garde `Origin` : s'il est présent, il doit être dans `allowed`. `null` et les schémas non http(s) sont refusés. */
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
          `Origine refusée : « ${origin} ». Une page web ne pilote pas ce serveur MCP sans être ` +
          'déclarée (GRAAL_MCP_ALLOWED_ORIGINS) — protection contre le DNS rebinding.',
      };
    }
  }
  return undefined;
}

/** Le corps dépasse la limite : 413. */
export class BodyTooLarge extends Error {
  readonly limit: number;
  constructor(limit: number, announced?: number) {
    super(
      `Corps de requête trop volumineux : ${announced === undefined ? 'plus de' : `${announced} octets annoncés, limite`} ` +
        `${limit} octets (GRAAL_MCP_MAX_BODY_BYTES).`,
    );
    this.name = 'BodyTooLarge';
    this.limit = limit;
  }
}

/** Le corps n'est pas du JSON : erreur d'analyse JSON-RPC (-32700), 400. */
export class BodyNotJson extends Error {
  constructor() {
    super('Corps de requête illisible : JSON attendu (JSON-RPC 2.0).');
    this.name = 'BodyNotJson';
  }
}

/**
 * Lit et analyse le corps JSON, sans jamais garder plus de `limit` octets.
 *
 * Par écouteurs et non par `for await` : sortir d'une boucle `for await` sur la requête la
 * DÉTRUIT, socket compris, et le 413 ne partirait jamais. Ici, la lecture s'arrête de mémoriser
 * au dépassement ; l'appelant répond 413 avec `Connection: close`.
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
