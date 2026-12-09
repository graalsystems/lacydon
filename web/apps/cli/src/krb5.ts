// SPDX-License-Identifier: Apache-2.0
import { readdir, stat } from 'node:fs/promises';
import { dirname, isAbsolute, join } from 'node:path';
import type { Context } from './context.ts';
import { CliError, EXIT } from './errors.ts';

/** Le marqueur du `krb5.conf` de graal (`KerberosUserSso.ANCHORS_PLACEHOLDER`). */
export const ANCHORS_PLACEHOLDER = '@GRAAL_PKINIT_ANCHORS@';

/** Realm de graal (`KerberosUserSso.REALM`) et principal d'utilisateur (un composant, ADR 0114). */
const REALM = /^[A-Z0-9](?:[A-Z0-9.-]{0,253}[A-Z0-9])?$/;
const USER_PRINCIPAL = /^([a-z][a-z0-9._-]{0,63})@([A-Z0-9][A-Z0-9.-]*)$/;
// eslint-disable-next-line no-control-regex -- c'est précisément ce qu'on refuse
const CONTROL = /[\u0000-\u001f\u007f]/;

export function checkRealm(realm: string): string {
  if (!REALM.test(realm)) throw new CliError(EXIT.error, `graal answered an unexpected realm: refused.`);
  return realm;
}

/** `nom@REALM` de l'appelant, tel que graal le rend ; rien d'autre ne part sur la ligne de `kinit`. */
export function checkPrincipal(principal: string, realm: string): string {
  const match = USER_PRINCIPAL.exec(principal);
  if (!match || match[2] !== realm) {
    throw new CliError(EXIT.error, `graal answered an unexpected principal: refused.`);
  }
  return principal;
}

/**
 * `proxy_url` (relais MS-KKDCP du lot KG2c) : une URL https sans rien qui puisse sortir de la valeur
 * d'une ligne du profil krb5 (retour à la ligne, accolade, espace).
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
 * Les seules clés que le `krb5.conf` de graal peut porter (`KerberosUserSso.krb5Conf`, plus ce dont un
 * relais KKDCP pourrait avoir besoin). Le fichier remplace `/etc/krb5.conf` pour tout le shell qui fait
 * `eval "$(graal kinit)"` : un serveur ne doit pas pouvoir y glisser un greffon (`[plugins] … module`),
 * un `include`, un cache par défaut ailleurs, un autre realm ni une autre ancre.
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

/** Le gabarit rendu par graal, vérifié ligne à ligne contre la liste blanche ci-dessus. */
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
 * Le `krb5.conf` du poste : celui que graal a rendu (vérifié par `checkKrb5Template`), l'ancre PKINIT
 * remplacée par le chemin où la CLI a écrit `ca_pem`, et, si graal annonce un relais KKDCP, chaque
 * `kdc = …` du realm remplacé par son URL (MIT ≥ 1.13 parle MS-KKDCP sur un `kdc = https://…`). Sans
 * relais, l'adresse rendue est gardée telle quelle : c'est celle du KDC dans le cluster.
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

/** Le cache par défaut : `KRB5CCNAME` s'il est posé, sinon le défaut de MIT, `FILE:/tmp/krb5cc_<uid>`. */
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
 * La ligne de `kinit` : un TABLEAU d'arguments passé à `spawn` sans shell — aucun caractère n'y est
 * interprété. Les chemins viennent de la CLI (répertoire temporaire), le principal est vérifié. MIT
 * sépare certificat et clé par une virgule dans `FILE:` : une virgule dans un chemin est refusée.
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

/** `klist -V` de MIT : « Kerberos 5 version 1.21.3 ». */
export function parseMitVersion(output: string): [number, number] | undefined {
  const match = /Kerberos 5 version (\d+)\.(\d+)/.exec(output);
  return match ? [Number(match[1]), Number(match[2])] : undefined;
}

/** Les programmes MIT du poste : `kinit` (ou `--kinit`), et `klist`/`kdestroy` à côté de lui. */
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

/** Les répertoires de bibliothèques où MIT range ses greffons, sur les systèmes courants. */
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
    // pas de /usr/lib : macOS sans Homebrew, ou un poste exotique
  }
  if (kinit) libdirs.unshift(join(dirname(dirname(kinit)), 'lib'));
  return libdirs;
}

/** Le premier greffon MIT présent parmi `<libdir>/krb5/plugins/<relative>`. */
async function hasPlugin(kinit: string | undefined, relative: string): Promise<boolean> {
  for (const dir of await libDirs(kinit)) {
    try {
      if ((await stat(join(dir, 'krb5', 'plugins', relative))).isFile()) return true;
    } catch {
      // absent ici
    }
  }
  return false;
}

/**
 * Le relais HTTPS du KDC (KKDCP, `kdc = https://…`) exige le greffon TLS de MIT (`k5tls`), un paquet À PART sur
 * Debian/Ubuntu (`krb5-k5tls`) : sans lui, `kinit` échoue en « Cannot contact any KDC », ce qui ressemble à une
 * panne du relais (mesuré sur dev, lot KG2f, 2026-11-09). Vérifié avant tout appel à `me/certificate`.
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
 * MIT krb5 ≥ 1.13 avec PKINIT, sinon un message clair. Heimdal (macOS) et Windows natif : hors périmètre
 * de la v1 (ADR 0114, ligne « Poste » : v1.1).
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

/** Une explication pour les échecs connus de `kinit`, sans rien deviner de plus. */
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
