// SPDX-License-Identifier: Apache-2.0
import type { Context } from './context.ts';
import { CliError, EXIT } from './errors.ts';
import { clean, http, type HttpResponse, str } from './http.ts';
import type { Session } from './store.ts';

/** `GET /kerberos/kdc/me/client-config` (schéma `KerberosClientConfig` du contrat). */
export type ClientConfig = {
  realm: string;
  kdc?: string;
  /** Relais KKDCP (lot KG2c) ; absent tant qu'il n'existe pas. */
  proxyUrl?: string;
  caPem: string;
  krb5Conf: string;
  principal: string;
};

/** `POST /kerberos/kdc/me/certificate` (schéma `KerberosCertificate`). */
export type IssuedCertificate = { principal: string; certificatePem: string; notAfter?: string };

const MESSAGES: Record<string, { message: string; hint?: string }> = {
  KERBEROS_SSO_USERS_DISABLED: {
    message: 'Kerberos tickets by SSO are disabled on the managed KDC of this tenant.',
    hint: 'A tenant administrator turns them on (PATCH /kerberos/kdc, sso_users: true).',
  },
  KERBEROS_USER_REVOKED: {
    message: 'your Kerberos principal was removed by an administrator: no certificate is issued to you.',
    hint: 'Ask a tenant administrator.',
  },
  KERBEROS_USER_NAME_TAKEN: {
    message: 'the Kerberos name derived from your user name belongs to another user.',
    hint: 'Ask a tenant administrator.',
  },
  KERBEROS_USER_NAME_INVALID: { message: 'no Kerberos principal can be derived from your user name.' },
  KERBEROS_USER_LIMIT: { message: 'the managed KDC already serves its maximum of users.' },
  KERBEROS_KDC_NOT_FOUND: { message: 'this tenant has no managed KDC.' },
  KERBEROS_PUBLIC_KEY_INVALID: { message: 'graal refused the public key of the CLI (EC P-256 expected).' },
};

/** Une réponse en erreur de graal-api → une erreur de la CLI, avec un code de sortie stable. */
export function apiError(response: HttpResponse, what: string): CliError {
  const text = (key: string) => {
    const value = str(response.json, key);
    return value ? clean(value).slice(0, 200) : undefined;
  };
  const code = text('code');
  const header = response.headers.get('x-request-id');
  const trace = text('traceId') ?? (header ? clean(header).slice(0, 64) : undefined);
  const reference = trace ? ` (reference ${trace})` : '';
  const known = code && Object.hasOwn(MESSAGES, code) ? MESSAGES[code] : undefined;
  if (response.status === 401) {
    return new CliError(EXIT.login, `${what}: graal refused the token.`, 'Run `graal login`.');
  }
  if (response.status === 403) {
    return new CliError(
      EXIT.refused,
      `${what}: only a human user of the tenant's realm gets a Kerberos ticket (not a platform administrator nor a machine token).`,
    );
  }
  if (response.status === 501) {
    const reason = text('reason');
    return new CliError(
      EXIT.disabled,
      `${what}: the managed KDC is turned off on this graal (${reason ?? code ?? 'feature_disabled'}).`,
    );
  }
  if (known && response.status < 500) {
    return new CliError(EXIT.refused, `${known.message}${reference}`, known.hint);
  }
  if (response.status === 503 || response.status === 504 || response.status >= 500) {
    return new CliError(
      EXIT.unavailable,
      `${what}: graal is unavailable (HTTP ${response.status}${reference}).`,
    );
  }
  const message = text('message');
  return new CliError(
    EXIT.refused,
    `${what}: HTTP ${response.status}${code ? ` ${code}` : ''}${message ? `: ${message}` : ''}${reference}.`,
  );
}

function headers(session: Session, json: boolean): Record<string, string> {
  const result: Record<string, string> = {
    Authorization: `Bearer ${session.accessToken}`,
    'X-Tenant': session.tenant,
    Accept: 'application/json',
  };
  if (json) result['Content-Type'] = 'application/json';
  return result;
}

export async function getClientConfig(ctx: Context, session: Session): Promise<ClientConfig> {
  const response = await http(ctx, `${session.apiUrl}/kerberos/kdc/me/client-config`, {
    headers: headers(session, false),
  });
  if (response.status !== 200) throw apiError(response, 'client-config');
  const realm = str(response.json, 'realm');
  const caPem = str(response.json, 'ca_pem');
  const krb5Conf = str(response.json, 'krb5_conf');
  const principal = str(response.json, 'principal');
  if (!realm || !caPem || !krb5Conf || !principal) {
    throw new CliError(EXIT.error, 'client-config: incomplete answer from graal.');
  }
  const config: ClientConfig = { realm, caPem, krb5Conf, principal };
  const kdc = str(response.json, 'kdc');
  const proxy = str(response.json, 'proxy_url');
  if (kdc) config.kdc = kdc;
  if (proxy) config.proxyUrl = proxy;
  return config;
}

/**
 * La première demande d'un utilisateur crée son principal : graal patche le KDC et attend jusqu'à 60 s,
 * puis rend 503 avec `Retry-After`. On réessaie alors deux fois, sans dépasser deux minutes d'attente.
 */
export async function issueCertificate(
  ctx: Context,
  session: Session,
  publicKeyPem: string,
): Promise<IssuedCertificate> {
  let waited = 0;
  for (let attempt = 0; ; attempt++) {
    const response = await http(ctx, `${session.apiUrl}/kerberos/kdc/me/certificate`, {
      method: 'POST',
      headers: headers(session, true),
      body: JSON.stringify({ public_key: publicKeyPem }),
      timeoutMs: 90_000,
    });
    if (response.status === 200) {
      const principal = str(response.json, 'principal');
      const certificatePem = str(response.json, 'certificate_pem');
      if (!principal || !certificatePem)
        throw new CliError(EXIT.error, 'certificate: incomplete answer from graal.');
      const issued: IssuedCertificate = { principal, certificatePem };
      const notAfter = str(response.json, 'not_after');
      if (notAfter) issued.notAfter = notAfter;
      return issued;
    }
    const retryAfter = Number(response.headers.get('retry-after') ?? '');
    if (response.status === 503 && attempt < 2 && Number.isFinite(retryAfter) && retryAfter >= 0) {
      const delay = Math.min(Math.max(retryAfter, 1), 60);
      if (waited + delay <= 120) {
        waited += delay;
        ctx.err(`graal is preparing your principal in the KDC; retrying in ${delay} s…\n`);
        await ctx.sleep(delay * 1000);
        continue;
      }
    }
    throw apiError(response, 'certificate');
  }
}
