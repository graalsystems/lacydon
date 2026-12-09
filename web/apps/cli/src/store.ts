// SPDX-License-Identifier: Apache-2.0
import { randomBytes } from 'node:crypto';
import { constants } from 'node:fs';
import { chmod, lstat, mkdir, open, rename, rm } from 'node:fs/promises';
import { isAbsolute, join } from 'node:path';
import type { Context } from './context.ts';
import { CliError, EXIT } from './errors.ts';

/**
 * Ce que `graal login` garde sur le poste. Le jeton de RAFRAÎCHISSEMENT y est : c'est lui qui évite de
 * refaire le device flow à chaque `graal kinit` pendant la session Keycloak de `graal-cli` (30 min
 * d'inactivité, 8 h au plus, posées par `CliClient`). Il ne vaut que sur ce client, dont le jeton
 * d'accès n'est accepté que sur `/kerberos/kdc/me/*` (ADR 0114, précision KG2b). Point de revue
 * sécurité : fichier 0600 dans un répertoire 0700, refusé à la lecture s'il est plus ouvert (comme ssh),
 * révoqué par `graal logout`.
 */
export type Session = {
  version: 1;
  /** Base du contrat, `…/api/v1`. */
  apiUrl: string;
  tenant: string;
  realm: string;
  issuer: string;
  clientId: string;
  tokenEndpoint: string;
  revocationEndpoint?: string;
  accessToken: string;
  /** Époque en millisecondes. */
  accessExpiresAt: number;
  refreshToken?: string;
  refreshExpiresAt?: number;
  username?: string;
  /** Realm KERBEROS du dernier `graal kinit` (≠ realm Keycloak), relu par `kdestroy` et revalidé. */
  kerberosRealm?: string;
};

export function configDir(ctx: Pick<Context, 'env' | 'home'>): string {
  const xdg = ctx.env['XDG_CONFIG_HOME'];
  const base = xdg && isAbsolute(xdg) ? xdg : join(ctx.home, '.config');
  return join(base, 'graal');
}

export const sessionPath = (ctx: Pick<Context, 'env' | 'home'>) => join(configDir(ctx), 'session.json');

/** Le krb5.conf et l'autorité PKINIT d'un realm : rien de secret, gardés pour `kvno` et les outils du poste. */
export const kerberosDir = (ctx: Pick<Context, 'env' | 'home'>, realm: string) =>
  join(configDir(ctx), 'kerberos', realm);

/** Un répertoire privé (0700), créé au besoin ; refusé s'il est un lien symbolique ou à quelqu'un d'autre. */
export async function ensurePrivateDir(path: string, ctx: Pick<Context, 'platform' | 'uid'>): Promise<void> {
  await mkdir(path, { recursive: true, mode: 0o700 });
  if (ctx.platform === 'win32') return;
  const info = await lstat(path);
  if (!info.isDirectory()) {
    throw new CliError(EXIT.error, `${path} is not a directory (a symbolic link is refused).`);
  }
  if (ctx.uid !== undefined && info.uid !== ctx.uid) {
    throw new CliError(EXIT.error, `${path} belongs to another user: refused.`);
  }
  if ((info.mode & 0o077) !== 0) await chmod(path, 0o700);
}

/**
 * Écrit un fichier 0600 de façon atomique : un fichier temporaire créé en exclusif (`wx`, jamais un lien
 * suivi), écrit, synchronisé, puis renommé sur la cible. Un lecteur ne voit jamais un fichier à moitié
 * écrit, ni un instant où le contenu serait lisible par un autre utilisateur.
 */
export async function writePrivateFile(
  path: string,
  content: string | Uint8Array,
  options: { sync?: boolean } = {},
): Promise<void> {
  const tmp = `${path}.${process.pid}.${randomBytes(6).toString('hex')}.tmp`;
  const handle = await open(tmp, 'wx', 0o600);
  try {
    try {
      await handle.writeFile(content);
      if (options.sync !== false) await handle.sync();
    } finally {
      await handle.close();
    }
    await rename(tmp, path);
  } catch (error) {
    // Jamais un temporaire laissé derrière : il porterait le même contenu que la cible.
    await rm(tmp, { force: true });
    throw error;
  }
}

export async function saveSession(ctx: Context, session: Session): Promise<string> {
  await ensurePrivateDir(configDir(ctx), ctx);
  const path = sessionPath(ctx);
  await writePrivateFile(path, `${JSON.stringify(session, null, 2)}\n`);
  return path;
}

/**
 * La session, ou `undefined` si l'on ne s'est jamais connecté. Ouverte SANS suivre de lien
 * (`O_NOFOLLOW`), mode et propriétaire contrôlés sur le descripteur ouvert (pas de course entre contrôle
 * et lecture). Un fichier trop ouvert est REFUSÉ — sauf `forRevocation` : `graal logout` le lit alors
 * une dernière fois, pour révoquer le jeton qui a pu fuiter, puis l'efface.
 */
export async function loadSession(
  ctx: Context,
  options: { forRevocation?: boolean } = {},
): Promise<Session | undefined> {
  const path = sessionPath(ctx);
  const flags = constants.O_RDONLY | (ctx.platform === 'win32' ? 0 : constants.O_NOFOLLOW);
  let handle;
  try {
    handle = await open(path, flags);
  } catch (error) {
    const code = (error as NodeJS.ErrnoException).code;
    if (code === 'ENOENT') return undefined;
    if (code === 'ELOOP') throw new CliError(EXIT.login, `${path} is a symbolic link: refused.`);
    throw error;
  }
  let text: string;
  try {
    const info = await handle.stat();
    if (ctx.platform !== 'win32') {
      if (!info.isFile()) throw new CliError(EXIT.login, `${path} is not a file: refused.`);
      if (ctx.uid !== undefined && info.uid !== ctx.uid) {
        throw new CliError(EXIT.login, `${path} belongs to another user: refused.`);
      }
      if ((info.mode & 0o077) !== 0 && !options.forRevocation) {
        throw new CliError(
          EXIT.login,
          `${path} is readable by other users (mode ${(info.mode & 0o777).toString(8)}): refused.`,
          'Run `graal logout` (it revokes the session) then `graal login` again: the refresh token may have been read.',
        );
      }
    }
    text = await handle.readFile('utf8');
  } finally {
    await handle.close();
  }
  let parsed: unknown;
  try {
    parsed = JSON.parse(text);
  } catch {
    throw new CliError(EXIT.login, `${path} is not readable.`, 'Run `graal login` again.');
  }
  if (!isSession(parsed)) {
    throw new CliError(EXIT.login, `${path} is not a graal session.`, 'Run `graal login` again.');
  }
  return parsed;
}

export async function deleteSession(ctx: Context): Promise<boolean> {
  const path = sessionPath(ctx);
  try {
    await rm(path);
    return true;
  } catch (error) {
    if ((error as NodeJS.ErrnoException).code === 'ENOENT') return false;
    throw error;
  }
}

function isSession(value: unknown): value is Session {
  if (typeof value !== 'object' || value === null) return false;
  const v = value as Record<string, unknown>;
  return (
    v['version'] === 1 &&
    ['apiUrl', 'tenant', 'realm', 'issuer', 'clientId', 'tokenEndpoint', 'accessToken'].every(
      (key) => typeof v[key] === 'string' && (v[key] as string).length > 0,
    ) &&
    typeof v['accessExpiresAt'] === 'number'
  );
}
