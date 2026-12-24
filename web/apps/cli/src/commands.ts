// SPDX-License-Identifier: Apache-2.0
import { generateKeyPairSync, X509Certificate } from 'node:crypto';
import { rmSync, statSync, writeFileSync } from 'node:fs';
import { chmod, lstat, mkdtemp, readdir, stat } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import { isAbsolute, join } from 'node:path';
import { getClientConfig, issueCertificate } from './api.ts';
import type { Context } from './context.ts';
import { CliError, EXIT } from './errors.ts';
import { clean } from './http.ts';
import {
  checkCache,
  checkK5tls,
  checkKerberos,
  checkPrincipal,
  checkProxyUrl,
  checkRealm,
  defaultCache,
  kinitArgs,
  kinitHint,
  renderKrb5Conf,
  tools,
} from './krb5.ts';
import {
  claims,
  DEFAULT_CLIENT_ID,
  deviceLogin,
  discover,
  freshSession,
  lookupRealm,
  normalizeTarget,
  readConsoleEnv,
  revoke,
} from './oidc.ts';
import {
  deleteSession,
  ensurePrivateDir,
  kerberosDir,
  loadSession,
  saveSession,
  type Session,
  sessionPath,
  writePrivateFile,
} from './store.ts';

const TENANT = /^[A-Za-z0-9][A-Za-z0-9._-]{0,127}$/;

/** A safe value for `eval "$(graal kinit)"`: between single quotes, with the single quote escaped. */
export const shellQuote = (value: string) => `'${value.split("'").join(`'\\''`)}'`;

export type LoginOptions = {
  url?: string;
  tenant?: string;
  realm?: string;
  oidcUrl?: string;
  clientId?: string;
  browser: boolean;
};

export async function login(ctx: Context, options: LoginOptions): Promise<void> {
  const url = options.url ?? ctx.env['GRAAL_URL'];
  const tenant = options.tenant ?? ctx.env['GRAAL_TENANT'];
  if (!url) throw new CliError(EXIT.usage, 'graal login: --url is required (the address of the console).');
  if (!tenant)
    throw new CliError(EXIT.usage, 'graal login: --tenant is required (the identifier of your tenant).');
  if (!TENANT.test(tenant))
    throw new CliError(EXIT.usage, `--tenant: "${tenant}" is not a tenant identifier.`);
  const clientId = options.clientId ?? DEFAULT_CLIENT_ID;
  const target = normalizeTarget(url, ctx);

  const oidcFromFlag = options.oidcUrl ?? ctx.env['GRAAL_OIDC_URL'];
  const consoleEnv = oidcFromFlag ? {} : await readConsoleEnv(ctx, target.origin);
  const apiUrl = consoleEnv.apiUrl ?? target.apiUrl;
  const realm = options.realm ?? (await lookupRealm(ctx, apiUrl, tenant));
  const oidcBaseUrl = oidcFromFlag ?? consoleEnv.oidcBaseUrl;
  if (!oidcBaseUrl) {
    throw new CliError(
      EXIT.usage,
      `cannot find the identity provider of ${target.origin} (no env.js).`,
      'Pass --oidc-url https://identity.example.com (the Keycloak of graal).',
    );
  }
  const provider = await discover(ctx, oidcBaseUrl, realm);
  const tokens = await deviceLogin(ctx, provider, clientId, { browser: options.browser });

  const token = claims(tokens.accessToken);
  if (token['iss'] !== provider.issuer || (token['azp'] !== undefined && token['azp'] !== clientId)) {
    throw new CliError(
      EXIT.error,
      'the identity provider returned a token for another issuer or client: refused.',
    );
  }
  const session: Session = {
    version: 1,
    apiUrl,
    tenant,
    realm,
    issuer: provider.issuer,
    clientId,
    tokenEndpoint: provider.tokenEndpoint,
    accessToken: tokens.accessToken,
    accessExpiresAt: tokens.accessExpiresAt,
  };
  if (provider.revocationEndpoint) session.revocationEndpoint = provider.revocationEndpoint;
  if (tokens.refreshToken) session.refreshToken = tokens.refreshToken;
  if (tokens.refreshExpiresAt) session.refreshExpiresAt = tokens.refreshExpiresAt;
  if (typeof token['preferred_username'] === 'string') session.username = token['preferred_username'];
  const path = await saveSession(ctx, session);
  ctx.err(`Signed in as ${session.username ?? '(unknown)'} on tenant ${tenant} (realm ${realm}).\n`);
  ctx.err(`Session saved in ${path} (mode 0600). Next: graal kinit\n`);
}

async function requireSession(ctx: Context): Promise<Session> {
  const stored = await loadSession(ctx);
  if (!stored)
    throw new CliError(EXIT.login, 'not signed in.', 'Run `graal login --url <console> --tenant <id>`.');
  const { session, changed } = await freshSession(ctx, stored);
  if (changed) await saveSession(ctx, session);
  return session;
}

export type KinitOptions = { cache?: string; kinit?: string; pkinitCheck: boolean };

const KEY_DIR_PREFIX = 'graal-kinit-';

/**
 * Where to write the private key for the duration of the `kinit`: in memory preferably — `$XDG_RUNTIME_DIR` (the user’s
 * 0700 tmpfs), then `/dev/shm` (Linux) —, otherwise `$TMPDIR` or the system temporary directory.
 */
async function keyDirectory(ctx: Context): Promise<string> {
  const candidates: { path: string; private: boolean }[] = [];
  const runtime = ctx.env['XDG_RUNTIME_DIR'];
  if (runtime && isAbsolute(runtime)) candidates.push({ path: runtime, private: true });
  if (ctx.platform === 'linux') candidates.push({ path: '/dev/shm', private: false });
  for (const candidate of candidates) {
    try {
      const info = await lstat(candidate.path);
      if (!info.isDirectory()) continue;
      if (
        candidate.private &&
        ((ctx.uid !== undefined && info.uid !== ctx.uid) || (info.mode & 0o077) !== 0)
      ) {
        continue;
      }
      return candidate.path;
    } catch {
      // absent
    }
  }
  const tmp = ctx.env['TMPDIR'];
  return tmp && isAbsolute(tmp) ? tmp : tmpdir();
}

/** The key directories of a `graal kinit` killed before it could delete them (SIGKILL, power cut): one’s own, 2 min old. */
async function removeOrphans(ctx: Context, base: string): Promise<void> {
  let entries: string[];
  try {
    entries = await readdir(base);
  } catch {
    return;
  }
  for (const entry of entries) {
    if (!entry.startsWith(KEY_DIR_PREFIX)) continue;
    const path = join(base, entry);
    try {
      const info = await lstat(path);
      if (!info.isDirectory() || (ctx.uid !== undefined && info.uid !== ctx.uid)) continue;
      if (ctx.now() - info.mtimeMs < 120_000) continue;
      rmSync(path, { recursive: true, force: true });
    } catch {
      // gone in the meantime
    }
  }
}

function sameKey(certificate: X509Certificate, publicKeyDer: Buffer): boolean {
  return Buffer.from(certificate.publicKey.export({ type: 'spki', format: 'der' })).equals(publicKeyDer);
}

/**
 * `graal kinit`: an EC P-256 pair IN MEMORY, the public key to graal, a 5-minute certificate in
 * return, then the workstation’s MIT `kinit`. The private key only touches the disk for the duration of the `kinit`, in
 * a 0700 directory deleted afterwards (its contents overwritten first), interruption included.
 */
export async function kinit(ctx: Context, options: KinitOptions): Promise<void> {
  // The workstation first: nothing goes to graal if its Kerberos cannot use the certificate.
  const t = tools(options.kinit);
  const cache = checkCache(options.cache ?? defaultCache(ctx));
  const checkOptions: { pkinitCheck: boolean; kinitPath?: string } = { pkinitCheck: options.pkinitCheck };
  if (options.kinit) checkOptions.kinitPath = options.kinit;
  const mit = await checkKerberos(ctx, t, checkOptions);
  const session = await requireSession(ctx);

  const config = await getClientConfig(ctx, session);
  const realm = checkRealm(config.realm);
  const principal = checkPrincipal(config.principal, realm);
  const proxyUrl = config.proxyUrl ? checkProxyUrl(config.proxyUrl, ctx.env) : undefined;
  if (proxyUrl) await checkK5tls(checkOptions);
  let authority: X509Certificate;
  try {
    authority = new X509Certificate(config.caPem);
  } catch {
    throw new CliError(EXIT.error, 'graal answered an unreadable PKINIT authority: refused.');
  }
  if (!authority.ca)
    throw new CliError(EXIT.error, 'graal answered a PKINIT authority that is not a CA: refused.');

  // Nothing secret: the authority and the krb5.conf stay for kvno and the Kerberos tools of the workstation.
  const dir = kerberosDir(ctx, realm);
  await ensurePrivateDir(dir, ctx);
  const caPath = join(dir, 'ca.pem');
  const confPath = join(dir, 'krb5.conf');
  await writePrivateFile(caPath, config.caPem.endsWith('\n') ? config.caPem : `${config.caPem}\n`);
  await writePrivateFile(confPath, renderKrb5Conf(config.krb5Conf, realm, caPath, proxyUrl));
  if (session.kerberosRealm !== realm) await saveSession(ctx, { ...session, kerberosRealm: realm });

  const keys = generateKeyPairSync('ec', { namedCurve: 'prime256v1' });
  const publicKeyPem = keys.publicKey.export({ type: 'spki', format: 'pem' }).toString();
  const publicKeyDer = Buffer.from(keys.publicKey.export({ type: 'spki', format: 'der' }));
  const issued = await issueCertificate(ctx, session, publicKeyPem);
  if (issued.principal !== principal) {
    throw new CliError(
      EXIT.error,
      `graal issued a certificate for ${clean(issued.principal)}, not ${principal}: refused.`,
    );
  }
  let certificate: X509Certificate;
  try {
    certificate = new X509Certificate(issued.certificatePem);
  } catch {
    throw new CliError(EXIT.error, 'graal answered an unreadable certificate: refused.');
  }
  if (!sameKey(certificate, publicKeyDer)) {
    throw new CliError(EXIT.error, 'the certificate does not carry the key of this CLI: refused.');
  }
  if (!certificate.checkIssued(authority) || !certificate.verify(authority.publicKey)) {
    throw new CliError(
      EXIT.error,
      'the certificate is not signed by the PKINIT authority of the realm: refused.',
    );
  }

  const base = await keyDirectory(ctx);
  await removeOrphans(ctx, base);
  const tmp = await mkdtemp(join(base, KEY_DIR_PREFIX));
  const certPath = join(tmp, 'cert.pem');
  const keyPath = join(tmp, 'key.pem');
  const wipe = () => {
    try {
      const size = statSync(keyPath).size;
      writeFileSync(keyPath, Buffer.alloc(size));
    } catch {
      // already deleted, or never written
    }
    rmSync(tmp, { recursive: true, force: true });
  };
  const codes: Partial<Record<NodeJS.Signals, number>> = {
    SIGINT: 130,
    SIGTERM: 143,
    SIGHUP: 129,
    SIGQUIT: 131,
  };
  const onSignal = (signal: NodeJS.Signals) => {
    wipe();
    process.exit(codes[signal] ?? 1);
  };
  const signals = Object.keys(codes) as NodeJS.Signals[];
  for (const signal of signals) process.once(signal, onSignal);
  let result;
  try {
    await chmod(tmp, 0o700);
    await writePrivateFile(certPath, issued.certificatePem, { sync: false });
    // Never synced to disk: it must only live for the duration of the kinit (tmpfs preferably).
    await writePrivateFile(keyPath, keys.privateKey.export({ type: 'pkcs8', format: 'pem' }).toString(), {
      sync: false,
    });
    result = await ctx.run(t.kinit, kinitArgs({ certPath, keyPath, cache, principal }), {
      env: { ...ctx.env, KRB5_CONFIG: confPath },
      timeoutMs: 60_000,
    });
  } finally {
    wipe();
    for (const signal of signals) process.removeListener(signal, onSignal);
  }
  if (result.error || result.code !== 0) {
    const detail = clean(
      (result.stderr || result.error?.message || '').trim().split('\n').slice(-3).join(' / '),
    );
    throw new CliError(
      EXIT.kinit,
      `kinit failed${result.code !== null ? ` (exit ${result.code})` : ''}: ${detail || 'no message'}`,
      kinitHint(result.stderr, Boolean(proxyUrl)),
    );
  }
  ctx.err(`Ticket obtained for ${principal} (MIT Kerberos ${mit}, cache ${cache}, 8 hours at most).\n`);
  ctx.err('To use it from this shell: eval "$(graal kinit)" — or export the two variables below.\n');
  ctx.out(`export KRB5_CONFIG=${shellQuote(confPath)}\nexport KRB5CCNAME=${shellQuote(cache)}\n`);
}

export type KdestroyOptions = { cache?: string; kinit?: string };

export async function kdestroy(ctx: Context, options: KdestroyOptions): Promise<void> {
  const t = tools(options.kinit);
  const cache = checkCache(options.cache ?? defaultCache(ctx));
  const env: NodeJS.ProcessEnv = { ...ctx.env };
  const session = await loadSession(ctx).catch(() => undefined);
  // The KERBEROS realm of the last kinit, revalidated: a path never comes from unchecked data.
  const realm = session?.kerberosRealm;
  if (realm && /^[A-Z0-9](?:[A-Z0-9.-]{0,253}[A-Z0-9])?$/.test(realm)) {
    const conf = join(kerberosDir(ctx, realm), 'krb5.conf');
    if (
      await stat(conf).then(
        () => true,
        () => false,
      )
    )
      env['KRB5_CONFIG'] = conf;
  }
  const result = await ctx.run(t.kdestroy, ['-c', cache], { env, timeoutMs: 30_000 });
  if (result.error) {
    throw new CliError(EXIT.kerberos, `cannot run ${t.kdestroy}: ${result.error.message}.`);
  }
  if (result.code !== 0) {
    if (/No credentials cache found|not found/i.test(result.stderr)) {
      ctx.err(`No ticket in ${cache}.\n`);
      return;
    }
    throw new CliError(
      EXIT.kinit,
      `kdestroy failed: ${clean(result.stderr.trim()) || `exit ${result.code}`}`,
    );
  }
  ctx.err(`Tickets destroyed (${cache}).\n`);
}

/**
 * `graal logout`: revokes, THEN deletes. A session that is too open (the token may have been read) is precisely
 * the one that must be revoked: it is read one last time for that. If the revocation fails, the
 * session is KEPT (code 8) so that one can retry; `--no-revoke` deletes it without revoking.
 */
export async function logout(ctx: Context, options: { revoke: boolean }): Promise<void> {
  let session: Session | undefined;
  try {
    session = await loadSession(ctx, { forRevocation: true });
  } catch {
    // Unreadable: nothing to revoke.
    session = undefined;
  }
  let revoked = false;
  if (session && options.revoke && session.refreshToken && session.revocationEndpoint) {
    revoked = await revoke(ctx, session);
    if (!revoked) {
      throw new CliError(
        EXIT.unavailable,
        'the identity provider did not revoke the session: it is kept on this workstation.',
        'Retry `graal logout`, or `graal logout --no-revoke` to remove it without revoking.',
      );
    }
  }
  const deleted = await deleteSession(ctx);
  if (!deleted) {
    ctx.err('Not signed in.\n');
    return;
  }
  ctx.err(
    revoked
      ? 'Signed out: session revoked at the identity provider and removed from this workstation.\n'
      : 'Signed out: session removed from this workstation, NOT revoked at the identity provider (it ends by itself in 30 minutes of inactivity, 8 hours at most).\n',
  );
  ctx.err('Kerberos tickets already obtained stay valid until they expire: graal kdestroy removes them.\n');
}

export async function whoami(ctx: Context, options: { json: boolean }): Promise<void> {
  const session = await loadSession(ctx);
  if (!session)
    throw new CliError(EXIT.login, 'not signed in.', 'Run `graal login --url <console> --tenant <id>`.');
  const now = ctx.now();
  const sessionEnds = session.refreshExpiresAt;
  const active =
    session.accessExpiresAt > now || (session.refreshToken !== undefined && (sessionEnds ?? now + 1) > now);
  const view = {
    user: session.username ?? null,
    tenant: session.tenant,
    realm: session.realm,
    api: session.apiUrl,
    issuer: session.issuer,
    client: session.clientId,
    session: active ? 'active' : 'expired',
    session_ends: sessionEnds ? new Date(sessionEnds).toISOString() : null,
    file: sessionPath(ctx),
  };
  if (options.json) {
    ctx.out(`${JSON.stringify(view, null, 2)}\n`);
  } else {
    const rows: [string, string][] = [
      ['user', view.user ?? '(unknown)'],
      ['tenant', view.tenant],
      ['realm', view.realm],
      ['api', view.api],
      ['issuer', view.issuer],
      ['session', view.session_ends ? `${view.session} (ends ${view.session_ends})` : view.session],
      ['file', view.file],
    ];
    ctx.out(rows.map(([key, value]) => `${key.padEnd(8)} ${value}\n`).join(''));
  }
  if (!active) throw new CliError(EXIT.login, 'the graal session expired.', 'Run `graal login`.');
}
