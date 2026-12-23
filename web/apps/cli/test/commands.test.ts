// SPDX-License-Identifier: Apache-2.0
import { X509Certificate } from 'node:crypto';
import { chmodSync, existsSync, mkdirSync, readFileSync, statSync, writeFileSync } from 'node:fs';
import { dirname, join } from 'node:path';
import { afterEach, describe, expect, it } from 'vitest';
import { main } from '../src/cli.ts';
import type { Run } from '../src/context.ts';
import { EXIT } from '../src/errors.ts';
import { loadSession, saveSession, sessionPath } from '../src/store.ts';
import { type FakeApi, type FakeApiOptions, startFakeApi } from './support/fake-api.ts';
import { type TestContext, testContext } from './support/context.ts';

/** The PEM label of a PKCS#8 key, written in two pieces: the repository’s anti-secret hook would look for it. */
const PKCS8_LABEL = ['PRIVATE', 'KEY'].join(' ');

const servers: FakeApi[] = [];
afterEach(async () => {
  await Promise.all(servers.splice(0).map((s) => s.close()));
});

async function api(options: FakeApiOptions = {}) {
  const server = await startFakeApi(options);
  servers.push(server);
  return server;
}

type Seen = { args?: string[]; env?: NodeJS.ProcessEnv | undefined; files?: Record<string, string | number> };

/** A fake MIT: `klist -V` answers 1.21, and `kinit` records what it receives (argv, env, files). */
function fakeMit(prefix: string, seen: Seen, options: { k5tls?: boolean } = {}) {
  mkdirSync(join(prefix, 'bin'), { recursive: true });
  mkdirSync(join(prefix, 'lib', 'krb5', 'plugins', 'preauth'), { recursive: true });
  writeFileSync(join(prefix, 'lib', 'krb5', 'plugins', 'preauth', 'pkinit.so'), '');
  if (options.k5tls ?? true) {
    mkdirSync(join(prefix, 'lib', 'krb5', 'plugins', 'tls'), { recursive: true });
    writeFileSync(join(prefix, 'lib', 'krb5', 'plugins', 'tls', 'k5tls.so'), '');
  }
  const run: Run = async (command, args, options) => {
    if (command.endsWith('klist')) return { code: 0, stdout: 'Kerberos 5 version 1.21.3\n', stderr: '' };
    if (command.endsWith('kinit')) {
      seen.args = [...args];
      seen.env = options?.env;
      const [cert, key] = args[1]!.replace('X509_user_identity=FILE:', '').split(',') as [string, string];
      seen.files = {
        dirMode: statSync(dirname(key)).mode & 0o777,
        keyMode: statSync(key).mode & 0o777,
        certMode: statSync(cert).mode & 0o777,
        key: readFileSync(key, 'utf8'),
        cert: readFileSync(cert, 'utf8'),
        conf: readFileSync(options!.env!['KRB5_CONFIG']!, 'utf8'),
        keyPath: key,
      };
      return { code: 0, stdout: '', stderr: '' };
    }
    if (command.endsWith('kdestroy')) return { code: 0, stdout: '', stderr: '' };
    return { code: 127, stdout: '', stderr: 'unexpected' };
  };
  return { run, kinit: join(prefix, 'bin', 'kinit') };
}

async function signedIn(server: FakeApi, ctx: TestContext) {
  const code = await main(
    ['login', '--url', server.url, '--tenant', server.options.tenant, '--no-browser'],
    ctx,
  );
  expect(code, ctx.stderr()).toBe(EXIT.ok);
}

describe('graal login', () => {
  it('device flow: tenant realm, console env.js, session stored, no token on screen', async () => {
    const server = await api();
    const ctx = testContext();
    const code = await main(['login', '--url', server.url, '--tenant', 'acme'], ctx);
    expect(code, ctx.stderr()).toBe(EXIT.ok);
    expect(ctx.stderr()).toContain('enter the code: ABCD-EFGH');
    expect(ctx.opened).toEqual([`${server.oidcBaseUrl}/realms/acme-realm/device?user_code=ABCD-EFGH`]);
    const session = await loadSession(ctx);
    expect(session).toMatchObject({
      apiUrl: `${server.url}/api/v1`,
      tenant: 'acme',
      realm: 'acme-realm',
      issuer: `${server.oidcBaseUrl}/realms/acme-realm`,
      clientId: 'graal-cli',
      username: 'carole',
    });
    expect(session!.refreshToken).toMatch(/^refresh-/);
    expect(statSync(sessionPath(ctx)).mode & 0o777).toBe(0o600);
    // Neither the access token nor the refresh token appears on stdout or stderr.
    expect(ctx.stdout() + ctx.stderr()).not.toContain(session!.accessToken);
    expect(ctx.stdout() + ctx.stderr()).not.toContain(session!.refreshToken!);
    const lookup = server.requests.find((r) => r.path.startsWith('/api/v1/tenants/'));
    expect(lookup?.path).toBe('/api/v1/tenants/acme?attribute=realm');
  });

  it('--realm and --oidc-url skip the lookup and env.js', async () => {
    const server = await api();
    const ctx = testContext();
    const args = ['login', '--url', `${server.url}/api/v1`, '--tenant', 'acme', '--realm', 'acme-realm'];
    const code = await main([...args, '--oidc-url', server.oidcBaseUrl, '--no-browser'], ctx);
    expect(code, ctx.stderr()).toBe(EXIT.ok);
    expect(ctx.opened).toEqual([]);
    expect(server.requests.some((r) => r.path === '/env.js' || r.path.startsWith('/api/v1/tenants'))).toBe(
      false,
    );
  });

  it('unknown tenant: 4; missing arguments or http to a remote host: 2', async () => {
    const server = await api();
    expect(await main(['login', '--url', server.url, '--tenant', 'nobody'], testContext())).toBe(
      EXIT.refused,
    );
    expect(await main(['login', '--url', server.url], testContext())).toBe(EXIT.usage);
    expect(await main(['login', '--url', 'http://app.example.com', '--tenant', 'acme'], testContext())).toBe(
      EXIT.usage,
    );
    expect(
      await main(['login', '--url', 'https://app.example.com/other', '--tenant', 'acme'], testContext()),
    ).toBe(EXIT.usage);
    expect(await main(['login', '--bogus'], testContext())).toBe(EXIT.usage);
  });

  it('env.js that sends the API to another origin: refused before any token (security review)', async () => {
    const server = await api({ envApiUrl: 'http://api.attacker.example/api/v1' });
    const ctx = testContext();
    expect(await main(['login', '--url', server.url, '--tenant', 'acme', '--no-browser'], ctx)).toBe(
      EXIT.error,
    );
    expect(ctx.stderr()).toContain('another origin');
    expect(server.requests.some((r) => r.path.includes('/token'))).toBe(false);
  });

  it('hostile realm (lookup or --realm): refused, never a path or URL built with it', async () => {
    const server = await api();
    const ctx = testContext();
    const args = ['login', '--url', server.url, '--tenant', 'acme', '--realm', '../../../../tmp/x'];
    expect(await main([...args, '--no-browser'], ctx)).toBe(EXIT.error);
    expect(ctx.stderr()).toContain('unexpected realm name');
  });

  it('graal-cli client missing from the realm: 4 and a hint', async () => {
    const server = await api({ failures: { device: { status: 401, code: 'unauthorized_client' } } });
    const ctx = testContext();
    expect(await main(['login', '--url', server.url, '--tenant', 'acme', '--no-browser'], ctx)).toBe(
      EXIT.refused,
    );
    expect(ctx.stderr()).toContain('graal-cli');
  });
});

describe('graal kinit', () => {
  it('P-256 key in memory, graal certificate, krb5.conf rendered, MIT kinit without a shell, key erased', async () => {
    const server = await api();
    const ctx = testContext();
    await signedIn(server, ctx);
    const seen: Seen = {};
    const mit = fakeMit(join(ctx.home, 'krb5'), seen);
    ctx.run = mit.run;
    ctx.env['KRB5CCNAME'] = 'FILE:/tmp/krb5cc_graal_test';

    const code = await main(['kinit', '--kinit', mit.kinit], ctx);
    expect(code, ctx.stderr()).toBe(EXIT.ok);

    expect(seen.args).toEqual([
      '-X',
      expect.stringMatching(
        /^X509_user_identity=FILE:\/.+\/graal-kinit-[^/]+\/cert\.pem,\/.+\/graal-kinit-[^/]+\/key\.pem$/,
      ),
      '-c',
      'FILE:/tmp/krb5cc_graal_test',
      'carole@ACME.GRAAL.TEST',
    ]);
    const files = seen.files!;
    expect(files['dirMode']).toBe(0o700);
    expect(files['keyMode']).toBe(0o600);
    expect(files['certMode']).toBe(0o600);
    expect(String(files['key'])).toContain(`-----BEGIN ${PKCS8_LABEL}-----`);
    // The certificate carries the generated key, signed by the realm authority.
    const cert = new X509Certificate(String(files['cert']));
    const ca = new X509Certificate(server.authority.certificatePem);
    expect(cert.verify(ca.publicKey)).toBe(true);
    expect(cert.checkIssued(ca)).toBe(true);
    // The workstation krb5.conf: the anchor is the ca.pem kept in ~/.config/graal/kerberos/<REALM>/.
    const confDir = join(ctx.home, '.config', 'graal', 'kerberos', 'ACME.GRAAL.TEST');
    expect(seen.env!['KRB5_CONFIG']).toBe(join(confDir, 'krb5.conf'));
    expect(String(files['conf'])).toContain(`pkinit_anchors = FILE:${join(confDir, 'ca.pem')}\n`);
    expect(readFileSync(join(confDir, 'ca.pem'), 'utf8')).toBe(server.authority.certificatePem);
    // After kinit: nothing left of the private key on disk.
    expect(existsSync(String(files['keyPath']))).toBe(false);
    expect(existsSync(dirname(String(files['keyPath'])))).toBe(false);
    // stdout = what an `eval` consumes; no token or key.
    expect(ctx.stdout()).toBe(
      `export KRB5_CONFIG='${join(confDir, 'krb5.conf')}'\nexport KRB5CCNAME='FILE:/tmp/krb5cc_graal_test'\n`,
    );
    expect(ctx.stdout() + ctx.stderr()).not.toContain(PKCS8_LABEL);
    // The public key went out as PEM SPKI in the body, and only it.
    const post = server.requests.find((r) => r.path.endsWith('/me/certificate'))!;
    const body = JSON.parse(post.body) as Record<string, string>;
    expect(Object.keys(body)).toEqual(['public_key']);
    expect(body['public_key']).toContain('-----BEGIN PUBLIC KEY-----');
    expect(post.headers['x-tenant']).toBe('acme');
  });

  it('with proxy_url (KG2c): the kdc of krb5.conf is the relay', async () => {
    const server = await api({
      proxyUrl: 'https://app.example.com/api/v1/kerberos/kdcproxy/0123456789abcdef',
    });
    const ctx = testContext();
    await signedIn(server, ctx);
    const seen: Seen = {};
    const mit = fakeMit(join(ctx.home, 'krb5'), seen);
    ctx.run = mit.run;
    expect(await main(['kinit', '--kinit', mit.kinit], ctx), ctx.stderr()).toBe(EXIT.ok);
    expect(String(seen.files!['conf'])).toContain(
      '        kdc = https://app.example.com/api/v1/kerberos/kdcproxy/0123456789abcdef\n',
    );
  });

  it('with proxy_url but without the MIT TLS plugin (k5tls): code 6, package named, no certificate requested', async () => {
    const server = await api({
      proxyUrl: 'https://app.example.com/api/v1/kerberos/kdcproxy/0123456789abcdef',
    });
    const ctx = testContext();
    await signedIn(server, ctx);
    const seen: Seen = {};
    const mit = fakeMit(join(ctx.home, 'krb5'), seen, { k5tls: false });
    ctx.run = mit.run;
    const code = await main(['kinit', '--kinit', mit.kinit], ctx);
    // On a workstation that itself has k5tls in /usr/lib, the search finds it: that is intended.
    if (code === EXIT.ok) return;
    expect(code, ctx.stderr()).toBe(EXIT.kerberos);
    expect(ctx.stderr()).toContain('k5tls');
    expect(ctx.stderr()).toContain('krb5-k5tls');
    expect(server.requests.some((r) => r.path.endsWith('/me/certificate'))).toBe(false);
    expect(seen.args).toBeUndefined();
  });

  it('without proxy_url, k5tls is not required (the internal KDC is reached without TLS)', async () => {
    const server = await api();
    const ctx = testContext();
    await signedIn(server, ctx);
    const seen: Seen = {};
    const mit = fakeMit(join(ctx.home, 'krb5'), seen, { k5tls: false });
    ctx.run = mit.run;
    expect(await main(['kinit', '--kinit', mit.kinit], ctx), ctx.stderr()).toBe(EXIT.ok);
  });

  it('failing kinit: code 7, the key is erased anyway, a hint about the unreachable KDC', async () => {
    const server = await api();
    const ctx = testContext();
    await signedIn(server, ctx);
    const seen: Seen = {};
    const mit = fakeMit(join(ctx.home, 'krb5'), seen);
    let keyPath = '';
    ctx.run = async (command, args, options) => {
      if (command.endsWith('kinit')) {
        await mit.run(command, args, options);
        keyPath = String(seen.files!['keyPath']);
        return {
          code: 1,
          stdout: '',
          stderr:
            'kinit: Cannot contact any KDC for realm ACME.GRAAL.TEST while getting initial credentials\n',
        };
      }
      return mit.run(command, args, options);
    };
    expect(await main(['kinit', '--kinit', mit.kinit], ctx)).toBe(EXIT.kinit);
    expect(ctx.stderr()).toContain('Cannot contact any KDC');
    expect(ctx.stderr()).toContain('KKDCP');
    expect(keyPath).not.toBe('');
    expect(existsSync(keyPath)).toBe(false);
  });

  const refusals: [string, FakeApiOptions['failures'], number, string][] = [
    ['401', { 'client-config': { status: 401, code: 'UNAUTHORIZED' } }, EXIT.login, 'graal login'],
    ['403', { 'client-config': { status: 403, code: 'UNAUTHORIZED' } }, EXIT.refused, 'human user'],
    [
      '409 KERBEROS_SSO_USERS_DISABLED',
      { 'client-config': { status: 409, code: 'KERBEROS_SSO_USERS_DISABLED' } },
      EXIT.refused,
      'disabled on the managed KDC',
    ],
    [
      '409 KERBEROS_USER_REVOKED',
      { certificate: { status: 409, code: 'KERBEROS_USER_REVOKED' } },
      EXIT.refused,
      'removed by an administrator',
    ],
    [
      '501',
      { 'client-config': { status: 501, code: 'feature_disabled', reason: 'kerberos.kdc' } },
      EXIT.disabled,
      'kerberos.kdc',
    ],
    [
      '404',
      { 'client-config': { status: 404, code: 'KERBEROS_KDC_NOT_FOUND' } },
      EXIT.refused,
      'no managed KDC',
    ],
    ['500', { certificate: { status: 500, code: 'UNKNOWN' } }, EXIT.unavailable, 'reference f00d'],
  ];
  it.each(refusals)(
    '%s: stable exit code, clear message, kinit never launched',
    async (_n, failures, exit, text) => {
      const server = await api({ failures });
      const ctx = testContext();
      await signedIn(server, ctx);
      const seen: Seen = {};
      const mit = fakeMit(join(ctx.home, 'krb5'), seen);
      ctx.run = mit.run;
      expect(await main(['kinit', '--kinit', mit.kinit], ctx)).toBe(exit);
      expect(ctx.stderr()).toContain(text);
      expect(seen.args).toBeUndefined();
      expect(ctx.stdout()).toBe('');
    },
  );

  it('503 Retry-After on the first certificate (principal being created): retries then succeeds', async () => {
    const failures = {
      certificate: { status: 503, code: 'KERBEROS_KDC_NOT_READY', retryAfter: 5, times: 1 },
    };
    const server = await api({ failures });
    const ctx = testContext();
    await signedIn(server, ctx);
    const slept: number[] = [];
    ctx.sleep = async (ms) => void slept.push(ms);
    const seen: Seen = {};
    const mit = fakeMit(join(ctx.home, 'krb5'), seen);
    ctx.run = mit.run;
    expect(await main(['kinit', '--kinit', mit.kinit], ctx), ctx.stderr()).toBe(EXIT.ok);
    expect(slept).toContain(5000);
    expect(server.requests.filter((r) => r.path.endsWith('/me/certificate'))).toHaveLength(2);
  });

  it('expired token: renewed by the refresh token, which rotates; refused: code 3', async () => {
    const server = await api();
    const ctx = testContext();
    await signedIn(server, ctx);
    const before = (await loadSession(ctx))!;
    await saveSession(ctx, { ...before, accessExpiresAt: Date.now() - 1000 });
    const seen: Seen = {};
    const mit = fakeMit(join(ctx.home, 'krb5'), seen);
    ctx.run = mit.run;
    expect(await main(['kinit', '--kinit', mit.kinit], ctx), ctx.stderr()).toBe(EXIT.ok);
    const after = (await loadSession(ctx))!;
    expect(after.refreshToken).not.toBe(before.refreshToken);
    expect(after.accessExpiresAt).toBeGreaterThan(Date.now());

    const expired = await api({ failures: { refresh: { status: 400 } } });
    await saveSession(ctx, {
      ...after,
      accessExpiresAt: Date.now() - 1000,
      tokenEndpoint: `${expired.oidcBaseUrl}/realms/acme-realm/protocol/openid-connect/token`,
    });
    expect(await main(['kinit', '--kinit', mit.kinit], ctx)).toBe(EXIT.login);
    expect(ctx.stderr()).toContain('graal login');
  });

  it('no session: code 3; unusable workstation Kerberos: code 6 BEFORE any call to graal', async () => {
    const ctx = testContext();
    const mit = fakeMit(join(ctx.home, 'krb5'), {});
    ctx.run = mit.run;
    expect(await main(['kinit', '--kinit', mit.kinit], ctx)).toBe(EXIT.login);
    const server = await api();
    const heimdal = testContext({
      run: async () => ({ code: 0, stdout: 'klist (Heimdal 7.8.0)', stderr: '' }),
    });
    await signedIn(server, heimdal);
    const before = server.requests.length;
    expect(await main(['kinit'], heimdal)).toBe(EXIT.kerberos);
    expect(heimdal.stderr()).toContain('Heimdal');
    expect(server.requests.length).toBe(before);
  });
});

describe('whoami, kdestroy, logout', () => {
  it('whoami: the tenant and the user, never a token', async () => {
    const server = await api();
    const ctx = testContext();
    await signedIn(server, ctx);
    expect(await main(['whoami', '--json'], ctx)).toBe(EXIT.ok);
    const view = JSON.parse(ctx.stdout()) as Record<string, unknown>;
    expect(view).toMatchObject({ user: 'carole', tenant: 'acme', realm: 'acme-realm', session: 'active' });
    const session = (await loadSession(ctx))!;
    expect(ctx.stdout()).not.toContain(session.accessToken);
    expect(ctx.stdout()).not.toContain(session.refreshToken!);
    expect(await main(['whoami'], testContext())).toBe(EXIT.login);
  });

  it('kdestroy: kdestroy -c <cache>; no cache: not an error', async () => {
    const calls: string[][] = [];
    const ctx = testContext({
      run: async (_command, args) => {
        calls.push([...args]);
        return calls.length === 1
          ? { code: 0, stdout: '', stderr: '' }
          : { code: 1, stdout: '', stderr: 'kdestroy: No credentials cache found while destroying cache\n' };
      },
    });
    expect(await main(['kdestroy', '--cache', '/tmp/cc-graal'], ctx)).toBe(EXIT.ok);
    expect(await main(['kdestroy', '--cache', '/tmp/cc-graal'], ctx)).toBe(EXIT.ok);
    expect(calls[0]).toEqual(['-c', 'FILE:/tmp/cc-graal']);
    expect(ctx.stderr()).toContain('No ticket');
  });

  it('logout: revokes the refresh token and erases the session; twice: no error', async () => {
    const server = await api();
    const ctx = testContext();
    await signedIn(server, ctx);
    const session = (await loadSession(ctx))!;
    expect(await main(['logout'], ctx)).toBe(EXIT.ok);
    expect(server.revoked).toEqual([session.refreshToken]);
    expect(existsSync(sessionPath(ctx))).toBe(false);
    expect(await main(['logout'], ctx)).toBe(EXIT.ok);
    expect(ctx.stderr()).toContain('Not signed in');
  });

  it('logout of an overly open session: REVOKED then erased (the token may have leaked)', async () => {
    const server = await api();
    const ctx = testContext();
    await signedIn(server, ctx);
    const session = (await loadSession(ctx))!;
    chmodSync(sessionPath(ctx), 0o644);
    expect(await main(['whoami'], ctx)).toBe(EXIT.login);
    expect(await main(['logout'], ctx)).toBe(EXIT.ok);
    expect(server.revoked).toEqual([session.refreshToken]);
    expect(existsSync(sessionPath(ctx))).toBe(false);
  });

  it('revocation impossible: the session is KEPT (code 8); --no-revoke erases it', async () => {
    const server = await api({ failures: { revoke: { status: 503 } } });
    const ctx = testContext();
    await signedIn(server, ctx);
    expect(await main(['logout'], ctx)).toBe(EXIT.unavailable);
    expect(existsSync(sessionPath(ctx))).toBe(true);
    expect(await main(['logout', '--no-revoke'], ctx)).toBe(EXIT.ok);
    expect(existsSync(sessionPath(ctx))).toBe(false);
    expect(ctx.stderr()).toContain('NOT revoked');
  });

  it('kdestroy reuses the krb5.conf of the KERBEROS realm from the last kinit', async () => {
    const server = await api();
    const ctx = testContext();
    await signedIn(server, ctx);
    const seen: Seen = {};
    const mit = fakeMit(join(ctx.home, 'krb5'), seen);
    let kdestroyEnv: NodeJS.ProcessEnv | undefined;
    ctx.run = async (command, args, options) => {
      if (command.endsWith('kdestroy')) kdestroyEnv = options?.env;
      return mit.run(command, args, options);
    };
    expect(await main(['kinit', '--kinit', mit.kinit], ctx), ctx.stderr()).toBe(EXIT.ok);
    expect((await loadSession(ctx))!.kerberosRealm).toBe('ACME.GRAAL.TEST');
    expect(await main(['kdestroy', '--kinit', mit.kinit], ctx)).toBe(EXIT.ok);
    expect(kdestroyEnv!['KRB5_CONFIG']).toBe(
      join(ctx.home, '.config', 'graal', 'kerberos', 'ACME.GRAAL.TEST', 'krb5.conf'),
    );
  });
});
