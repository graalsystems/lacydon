// SPDX-License-Identifier: Apache-2.0
import { readdir, stat } from 'node:fs/promises';
import { dirname, isAbsolute, join } from 'node:path';
import type { Context } from './context.ts';
import { CliError, EXIT } from './errors.ts';

/** The marker of graal’s `krb5.conf` (`KerberosUserSso.ANCHORS_PLACEHOLDER`). */
export const ANCHORS_PLACEHOLDER = '@GRAAL_PKINIT_ANCHORS@';

/** graal realm (`KerberosUserSso.REALM`) and user principal (one component, ADR 0114). */
const REALM = /^[A-Z0-9](?:[A-Z0-9.-]{0,253}[A-Z0-9])?$/;
const USER_PRINCIPAL = /^([a-z][a-z0-9._-]{0,63})@([A-Z0-9][A-Z0-9.-]*)$/;
// eslint-disable-next-line no-control-regex -- this is precisely what we reject
const CONTROL = /[\u0000-\u001f\u007f]/;

export function checkRealm(realm: string): string {
  if (!REALM.test(realm)) throw new CliError(EXIT.error, `graal answered an unexpected realm: refused.`);
  return realm;
}

/** The caller’s `name@REALM`, as graal returns it; nothing else goes onto the `kinit` line. */
export function checkPrincipal(principal: string, realm: string): string {
  const match = USER_PRINCIPAL.exec(principal);
  if (!match || match[2] !== realm) {
    throw new CliError(EXIT.error, `graal answered an unexpected principal: refused.`);
  }
  return principal;
}

/**
 * `proxy_url` (MS-KKDCP relay of lot KG2c): an https URL with nothing that could escape the value
 * of a krb5 profile line (line break, brace, space).
 */
export function checkProxyUrl(raw: string, env: NodeJS.ProcessEnv): string {
  let url: URL;
  try {
    url = new URL(raw);
  } catch {
    throw new CliError(EXIT.error, 'graal answered a proxy_url that is not a URL: refused.');
  }
  const insecure = url.protocol === 'http:' && env['GRAAL_CLI_INSECURE_HTTP'] === '1';
  if ((url.protocol !== 'https:' && !insecure) || url.username || url.password || /[\s{}]/.test(raw)) {
    throw new CliError(EXIT.error, 'graal answered an unusable proxy_url (https expected): refused.');
  }
  return raw;
}

/**
 * The only keys graal’s `krb5.conf` may carry (`KerberosUserSso.krb5Conf`, plus what a
 * KKDCP relay might need). The file replaces `/etc/krb5.conf` for the whole shell that runs
 * `eval "$(graal kinit)"`: a server must not be able to slip into it a plugin (`[plugins] … module`),
 * an `include`, a default cache elsewhere, another realm or another anchor.
 */
const LIBDEFAULTS = new Set([
  'default_realm',
  'dns_lookup_kdc',
  'dns_lookup_realm',
  'dns_canonicalize_hostname',
  'rdns',
  'udp_preference_limit',
  'allow_weak_crypto',
  'default_tkt_enctypes',
  'default_tgs_enctypes',
  'permitted_enctypes',
  'forwardable',
  'proxiable',
  'noaddresses',
  'ticket_lifetime',
  'renew_lifetime',
  'clockskew',
]);
const REALM_KEYS = new Set([
  'kdc',
  'pkinit_anchors',
  'pkinit_eku_checking',
  'pkinit_kdc_hostname',
  'http_anchors',
]);
const KDC_ADDRESS = /^[A-Za-z0-9](?:[A-Za-z0-9.-]{0,253})(?::\d{1,5})?$/;
const VALUE = /^[A-Za-z0-9 ._:/@,+=-]*$/;

/** The template returned by graal, checked line by line against the allowlist above. */
export function checkKrb5Template(template: string, realm: string): void {
  const refuse = (why: string) => {
    throw new CliError(EXIT.error, `graal answered an unexpected krb5.conf (${why}): refused.`);
  };
  let section = '';
  let inRealm = false;
  for (const raw of template.split('\n')) {
    const line = raw.replace(/\r$/, '').trim();
    if (CONTROL.test(raw.replace(/\r$/, '').replace(/\t/g, ' '))) refuse('control character');
    if (line === '' || line.startsWith('#') || line.startsWith(';')) continue;
    const header = /^\[([a-z_]+)\]$/.exec(line);
    if (header) {
      if (inRealm) refuse('unclosed realm block');
      section = header[1]!;
      if (section !== 'libdefaults' && section !== 'realms') refuse(`section [${section}]`);
      continue;
    }
    if (section === 'realms' && !inRealm) {
      const opener = /^([A-Z0-9.-]+)\s*=\s*\{$/.exec(line);
      if (!opener || opener[1] !== realm) refuse('realm block');
      inRealm = true;
      continue;
    }
    if (inRealm && line === '}') {
      inRealm = false;
      continue;
    }
    const pair = /^([a-z0-9_]+)\s*=\s*(.*)$/.exec(line);
    if (!pair) refuse('line');
    const [, key, value] = pair as unknown as [string, string, string];
    if (!VALUE.test(value.replace(ANCHORS_PLACEHOLDER, ''))) refuse(`value of ${key}`);
    if (section === 'libdefaults') {
      if (!LIBDEFAULTS.has(key)) refuse(`key ${key}`);
      if (key === 'default_realm' && value !== realm) refuse('default_realm');
    } else if (inRealm) {
      if (!REALM_KEYS.has(key)) refuse(`key ${key}`);
      if (key === 'pkinit_anchors' && value !== `FILE:${ANCHORS_PLACEHOLDER}`) refuse('pkinit_anchors');
      if (key === 'kdc' && !KDC_ADDRESS.test(value) && !value.startsWith('https://')) refuse('kdc');
    } else {
      refuse('key outside a section');
    }
  }
  if (inRealm) refuse('unclosed realm block');
}

/**
 * The workstation `krb5.conf`: the one graal returned (checked by `checkKrb5Template`), the PKINIT anchor
 * replaced with the path where the CLI wrote `ca_pem`, and, if graal announces a KKDCP relay, each
 * `kdc = …` of the realm replaced with its URL (MIT ≥ 1.13 speaks MS-KKDCP on a `kdc = https://…`). Without
 * a relay, the returned address is kept as is: it is that of the KDC in the cluster.
 */
export function renderKrb5Conf(
  template: string,
  realm: string,
  anchorsPath: string,
  proxyUrl?: string,
): string {
  if (!isAbsolute(anchorsPath) || CONTROL.test(anchorsPath)) {
    throw new CliError(EXIT.error, `cannot use ${JSON.stringify(anchorsPath)} as the PKINIT anchor path.`);
  }
  if (!template.includes(ANCHORS_PLACEHOLDER)) {
    throw new CliError(EXIT.error, `graal answered a krb5.conf without ${ANCHORS_PLACEHOLDER}: refused.`);
  }
  checkKrb5Template(template, realm);
  let conf = template.split(ANCHORS_PLACEHOLDER).join(anchorsPath);
  if (proxyUrl) {
    let replaced = 0;
    conf = conf.replace(/^([ \t]*)kdc[ \t]*=.*$/gm, (_line, indent: string) => {
      replaced++;
      return `${indent}kdc = ${proxyUrl}`;
    });
    if (replaced === 0)
      throw new CliError(EXIT.error, 'graal answered a krb5.conf without any kdc line: refused.');
  }
  return conf.endsWith('\n') ? conf : `${conf}\n`;
}

/** The default cache: `KRB5CCNAME` if set, otherwise the MIT default, `FILE:/tmp/krb5cc_<uid>`. */
export function defaultCache(ctx: Pick<Context, 'env' | 'uid'>): string {
  const fromEnv = ctx.env['KRB5CCNAME'];
  if (fromEnv) return fromEnv;
  return `FILE:/tmp/krb5cc_${ctx.uid ?? 'graal'}`;
}

export function checkCache(cache: string): string {
  if (!cache || cache.startsWith('-') || CONTROL.test(cache)) {
    throw new CliError(
      EXIT.usage,
      '--cache: expected a credential cache name such as FILE:/tmp/krb5cc_graal.',
    );
  }
  return isAbsolute(cache) ? `FILE:${cache}` : cache;
}

/**
 * The `kinit` line: an ARRAY of arguments passed to `spawn` without a shell — no character is
 * interpreted there. The paths come from the CLI (temporary directory), the principal is checked. MIT
 * separates certificate and key with a comma in `FILE:`: a comma in a path is rejected.
 */
export function kinitArgs(options: {
  certPath: string;
  keyPath: string;
  cache: string;
  principal: string;
}): string[] {
  for (const path of [options.certPath, options.keyPath]) {
    if (!isAbsolute(path) || path.includes(',') || CONTROL.test(path)) {
      throw new CliError(EXIT.error, `cannot pass ${JSON.stringify(path)} to kinit.`);
    }
  }
  if (!USER_PRINCIPAL.test(options.principal))
    throw new CliError(EXIT.error, 'unexpected principal: refused.');
  return [
    '-X',
    `X509_user_identity=FILE:${options.certPath},${options.keyPath}`,
    '-c',
    checkCache(options.cache),
    options.principal,
  ];
}

/** MIT’s `klist -V`: "Kerberos 5 version 1.21.3". */
export function parseMitVersion(output: string): [number, number] | undefined {
  const match = /Kerberos 5 version (\d+)\.(\d+)/.exec(output);
  return match ? [Number(match[1]), Number(match[2])] : undefined;
}

/** The MIT programs of the workstation: `kinit` (or `--kinit`), and `klist`/`kdestroy` next to it. */
export type Tools = { kinit: string; klist: string; kdestroy: string };

export function tools(kinit: string | undefined): Tools {
  if (!kinit) return { kinit: 'kinit', klist: 'klist', kdestroy: 'kdestroy' };
  if (!isAbsolute(kinit) || CONTROL.test(kinit)) {
    throw new CliError(EXIT.usage, '--kinit: give the absolute path of the MIT kinit.');
  }
  const dir = dirname(kinit);
  return { kinit, klist: join(dir, 'klist'), kdestroy: join(dir, 'kdestroy') };
}

const PKINIT_HINT =
  'Install the PKINIT plugin of MIT Kerberos (Debian/Ubuntu: krb5-user krb5-pkinit; Fedora/RHEL: krb5-workstation krb5-pkinit; Alpine: krb5 krb5-pkinit), or pass --no-pkinit-check if it lives elsewhere.';

const K5TLS_HINT =
  'Install the TLS plugin of MIT Kerberos (Debian/Ubuntu: krb5-k5tls ca-certificates; Fedora/RHEL: krb5-workstation, which carries it; Alpine: krb5), or pass --no-pkinit-check if it lives elsewhere.';

/** The library directories where MIT stores its plugins, on common systems. */
async function libDirs(kinit: string | undefined): Promise<string[]> {
  const libdirs = [
    '/usr/lib64',
    '/usr/lib',
    '/usr/local/lib',
    '/opt/homebrew/opt/krb5/lib',
    '/usr/local/opt/krb5/lib',
  ];
  try {
    for (const entry of await readdir('/usr/lib')) {
      if (/-linux-gnu|-linux-musl/.test(entry)) libdirs.push(join('/usr/lib', entry));
    }
  } catch {
    // no /usr/lib: macOS without Homebrew, or an exotic workstation
  }
  if (kinit) libdirs.unshift(join(dirname(dirname(kinit)), 'lib'));
  return libdirs;
}

/** The first MIT plugin present among `<libdir>/krb5/plugins/<relative>`. */
async function hasPlugin(kinit: string | undefined, relative: string): Promise<boolean> {
  for (const dir of await libDirs(kinit)) {
    try {
      if ((await stat(join(dir, 'krb5', 'plugins', relative))).isFile()) return true;
    } catch {
      // absent here
    }
  }
  return false;
}

/**
 * The HTTPS relay of the KDC (KKDCP, `kdc = https://…`) requires the MIT TLS plugin (`k5tls`), a SEPARATE package on
 * Debian/Ubuntu (`krb5-k5tls`): without it, `kinit` fails with "Cannot contact any KDC", which looks like a
 * relay outage (measured on dev, lot KG2f, 2026-11-09). Checked before any call to `me/certificate`.
 */
export async function checkK5tls(options: { pkinitCheck: boolean; kinitPath?: string }): Promise<void> {
  if (!options.pkinitCheck) return;
  if (!(await hasPlugin(options.kinitPath, join('tls', 'k5tls.so')))) {
    throw new CliError(
      EXIT.kerberos,
      'the TLS plugin of MIT Kerberos (k5tls) was not found: it is needed to reach the HTTPS KDC proxy of graal.',
      K5TLS_HINT,
    );
  }
}

/**
 * MIT krb5 ≥ 1.13 with PKINIT, otherwise a clear message. Heimdal (macOS) and native Windows: out of scope
 * for v1 (ADR 0114, "Workstation" row: v1.1).
 */
export async function checkKerberos(
  ctx: Context,
  t: Tools,
  options: { pkinitCheck: boolean; kinitPath?: string },
): Promise<string> {
  if (ctx.platform === 'win32') {
    throw new CliError(
      EXIT.kerberos,
      'Windows is not supported by graal kinit yet (planned for v1.1).',
      'Use WSL with MIT Kerberos (krb5-user krb5-pkinit).',
    );
  }
  const result = await ctx.run(t.klist, ['-V'], { timeoutMs: 10_000 });
  const output = `${result.stdout}\n${result.stderr}`;
  const version = parseMitVersion(output);
  if (!version) {
    if (result.error && (result.error as NodeJS.ErrnoException).code === 'ENOENT') {
      throw new CliError(
        EXIT.kerberos,
        `MIT Kerberos was not found (${t.klist}).`,
        ctx.platform === 'darwin'
          ? 'Install MIT Kerberos (brew install krb5) and pass --kinit "$(brew --prefix krb5)/bin/kinit".'
          : 'Install MIT Kerberos with PKINIT (Debian/Ubuntu: krb5-user krb5-pkinit).',
      );
    }
    const heimdal = /heimdal/i.test(output) || ctx.platform === 'darwin';
    throw new CliError(
      EXIT.kerberos,
      heimdal
        ? 'this Kerberos is Heimdal (the one of macOS): graal kinit needs MIT Kerberos (Heimdal support is planned for v1.1).'
        : 'this Kerberos is not MIT Kerberos: graal kinit needs MIT Kerberos 1.13 or later.',
      heimdal ? 'brew install krb5, then pass --kinit "$(brew --prefix krb5)/bin/kinit".' : undefined,
    );
  }
  const [major, minor] = version;
  if (major < 1 || (major === 1 && minor < 13)) {
    throw new CliError(EXIT.kerberos, `MIT Kerberos ${major}.${minor} is too old: 1.13 or later is needed.`);
  }
  if (options.pkinitCheck && !(await hasPlugin(options.kinitPath, join('preauth', 'pkinit.so')))) {
    throw new CliError(EXIT.kerberos, 'the PKINIT plugin of MIT Kerberos was not found.', PKINIT_HINT);
  }
  return `${major}.${minor}`;
}

/** An explanation for the known `kinit` failures, without guessing anything more. */
export function kinitHint(stderr: string, proxied: boolean): string | undefined {
  if (/Cannot contact any KDC|Cannot find KDC|unable to reach any KDC/i.test(stderr)) {
    return proxied
      ? 'The HTTPS KDC proxy of graal did not answer (check that the TLS plugin of MIT Kerberos, krb5-k5tls, is installed).'
      : 'The managed KDC is reachable only inside the cluster until graal offers its HTTPS KDC proxy (KKDCP).';
  }
  if (/Preauthentication failed|PKINIT|certificate/i.test(stderr)) {
    return 'The KDC refused the PKINIT certificate: run graal kinit again (the certificate lives 5 minutes).';
  }
  if (/revoked|Client .* not found/i.test(stderr)) {
    return 'The KDC does not know this principal (yet): retry in a minute, or ask a tenant administrator.';
  }
  return undefined;
}
