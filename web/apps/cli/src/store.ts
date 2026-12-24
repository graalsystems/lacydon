// SPDX-License-Identifier: Apache-2.0
import { randomBytes } from 'node:crypto';
import { constants } from 'node:fs';
import { chmod, lstat, mkdir, open, rename, rm } from 'node:fs/promises';
import { isAbsolute, join } from 'node:path';
import type { Context } from './context.ts';
import { CliError, EXIT } from './errors.ts';

/**
 * What `graal login` keeps on the workstation. The REFRESH token is in it: it is what avoids
 * redoing the device flow at every `graal kinit` during the Keycloak session of `graal-cli` (30 min
 * of inactivity, 8 h at most, set by `CliClient`). It is only valid on that client, whose access
 * token is only accepted on `/kerberos/kdc/me/*` (ADR 0114, KG2b clarification). Security
 * review point: 0600 file in a 0700 directory, refused on read if it is more open (like ssh),
 * revoked by `graal logout`.
 */
export type Session = {
  version: 1;
  /** Base of the contract, `…/api/v1`. */
  apiUrl: string;
  tenant: string;
  realm: string;
  issuer: string;
  clientId: string;
  tokenEndpoint: string;
  revocationEndpoint?: string;
  accessToken: string;
  /** Epoch in milliseconds. */
  accessExpiresAt: number;
  refreshToken?: string;
  refreshExpiresAt?: number;
  username?: string;
  /** KERBEROS realm of the last `graal kinit` (≠ Keycloak realm), read back by `kdestroy` and revalidated. */
  kerberosRealm?: string;
};

export function configDir(ctx: Pick<Context, 'env' | 'home'>): string {
  const xdg = ctx.env['XDG_CONFIG_HOME'];
  const base = xdg && isAbsolute(xdg) ? xdg : join(ctx.home, '.config');
  return join(base, 'graal');
}

export const sessionPath = (ctx: Pick<Context, 'env' | 'home'>) => join(configDir(ctx), 'session.json');

/** The krb5.conf and the PKINIT authority of a realm: nothing secret, kept for `kvno` and the workstation tools. */
export const kerberosDir = (ctx: Pick<Context, 'env' | 'home'>, realm: string) =>
  join(configDir(ctx), 'kerberos', realm);

/** A private directory (0700), created if needed; refused if it is a symbolic link or belongs to someone else. */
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
 * Writes a 0600 file atomically: a temporary file created exclusively (`wx`, never a followed
 * link), written, synced, then renamed onto the target. A reader never sees a half-written
 * file, nor a moment where the content would be readable by another user.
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
    // Never a temporary file left behind: it would carry the same content as the target.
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
 * The session, or `undefined` if one never signed in. Opened WITHOUT following a link
 * (`O_NOFOLLOW`), mode and owner checked on the open descriptor (no race between check
 * and read). A file that is too open is REFUSED — except with `forRevocation`: `graal logout` then reads it
 * one last time, to revoke the token that may have leaked, then deletes it.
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
