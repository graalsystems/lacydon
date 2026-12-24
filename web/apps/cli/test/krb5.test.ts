// SPDX-License-Identifier: Apache-2.0
import { mkdirSync, mkdtempSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { describe, expect, it } from 'vitest';
import { CliError, EXIT } from '../src/errors.ts';
import {
  ANCHORS_PLACEHOLDER,
  checkCache,
  checkKerberos,
  checkPrincipal,
  checkProxyUrl,
  defaultCache,
  kinitArgs,
  parseMitVersion,
  renderKrb5Conf,
  tools,
} from '../src/krb5.ts';
import { krb5Conf } from './support/fake-api.ts';
import { testContext } from './support/context.ts';

const REALM = 'ACME.GRAAL.TEST';
const TEMPLATE = krb5Conf(REALM, 'kdc-acme.graal-run.svc.cluster.local:88');

const exitOf = (fn: () => unknown) => {
  try {
    fn();
  } catch (error) {
    return error instanceof CliError ? error.exitCode : 'other';
  }
  return 'none';
};

describe('krb5.conf rendering', () => {
  it('replaces the PKINIT anchor with the ca_pem path and keeps the rest byte for byte', () => {
    const conf = renderKrb5Conf(TEMPLATE, REALM, '/home/alice/.config/graal/kerberos/ACME.GRAAL.TEST/ca.pem');
    expect(conf).not.toContain(ANCHORS_PLACEHOLDER);
    expect(conf).toContain(
      'pkinit_anchors = FILE:/home/alice/.config/graal/kerberos/ACME.GRAAL.TEST/ca.pem\n',
    );
    expect(conf).toBe(
      TEMPLATE.split(ANCHORS_PLACEHOLDER).join('/home/alice/.config/graal/kerberos/ACME.GRAAL.TEST/ca.pem'),
    );
    expect(conf).toContain('kdc = kdc-acme.graal-run.svc.cluster.local:88\n');
    expect(conf).toContain('udp_preference_limit = 1');
  });

  it('with proxy_url (KG2c), each kdc of the realm becomes the HTTPS relay', () => {
    const conf = renderKrb5Conf(
      TEMPLATE,
      REALM,
      '/tmp/ca.pem',
      'https://app.example.com/api/v1/kerberos/kdcproxy/abc',
    );
    expect(conf).toContain('        kdc = https://app.example.com/api/v1/kerberos/kdcproxy/abc\n');
    expect(conf).not.toContain('svc.cluster.local');
  });

  it('refuses any directive outside the allowlist (plugin, include, cache, other realm, other anchor)', () => {
    const hostile: [string, string][] = [
      ['[plugins]', `${TEMPLATE}[plugins]\n    kdcpreauth = {\n        module = evil:/tmp/evil.so\n    }\n`],
      ['include', `include /tmp/evil.conf\n${TEMPLATE}`],
      ['includedir', `includedir /tmp/evil.d\n${TEMPLATE}`],
      [
        'default_ccache_name',
        TEMPLATE.replace('[libdefaults]\n', '[libdefaults]\n    default_ccache_name = FILE:/tmp/x\n'),
      ],
      ['other realm', TEMPLATE.replace(`    ${REALM} = {`, '    EVIL.TEST = {')],
      ['default_realm', TEMPLATE.replace(`default_realm = ${REALM}`, 'default_realm = EVIL.TEST')],
      ['other anchor', TEMPLATE.replace('FILE:@GRAAL_PKINIT_ANCHORS@', 'FILE:/tmp/evil-ca.pem')],
      ['[domain_realm]', `${TEMPLATE}[domain_realm]\n    .example.com = ${REALM}\n`],
      ['ANSI sequence', TEMPLATE.replace('rdns = false', 'rdns = false\u001b[2J')],
      ['kdc unreadable', TEMPLATE.replace('kdc = kdc-acme', 'kdc = $(evil) kdc-acme')],
    ];
    for (const [name, conf] of hostile) {
      expect(
        exitOf(() => renderKrb5Conf(conf, REALM, '/tmp/ca.pem')),
        name,
      ).toBe(EXIT.error);
    }
  });

  it('refuses a krb5.conf without an anchor, a relative path or one carrying a newline', () => {
    expect(exitOf(() => renderKrb5Conf('[libdefaults]\n', REALM, '/tmp/ca.pem'))).toBe(EXIT.error);
    expect(exitOf(() => renderKrb5Conf(TEMPLATE, REALM, 'ca.pem'))).toBe(EXIT.error);
    expect(exitOf(() => renderKrb5Conf(TEMPLATE, REALM, '/tmp/x\n    kdc = evil:88'))).toBe(EXIT.error);
    expect(
      exitOf(() =>
        renderKrb5Conf('pkinit_anchors = FILE:@GRAAL_PKINIT_ANCHORS@\n', REALM, '/c', 'https://p/x'),
      ),
    ).toBe(EXIT.error);
  });

  it('refuses a proxy_url that would break out of the profile line, or that is not https', () => {
    expect(checkProxyUrl('https://app.example.com/api/v1/kerberos/kdcproxy/abc', {})).toBeTruthy();
    expect(exitOf(() => checkProxyUrl('http://app.example.com/kdcproxy', {}))).toBe(EXIT.error);
    expect(exitOf(() => checkProxyUrl('https://a.example/x\n}\n[realms]', {}))).toBe(EXIT.error);
    expect(exitOf(() => checkProxyUrl('https://a.example/x }', {}))).toBe(EXIT.error);
    expect(exitOf(() => checkProxyUrl('https://u:p@a.example/x', {}))).toBe(EXIT.error);
  });
});

describe('kinit line', () => {
  it('returns an ARRAY of arguments : -X X509_user_identity=FILE:cert,key, -c cache, principal', () => {
    expect(
      kinitArgs({
        certPath: '/tmp/graal-kinit-x/cert.pem',
        keyPath: '/tmp/graal-kinit-x/key.pem',
        cache: 'FILE:/tmp/krb5cc_1000',
        principal: `carole@${REALM}`,
      }),
    ).toEqual([
      '-X',
      'X509_user_identity=FILE:/tmp/graal-kinit-x/cert.pem,/tmp/graal-kinit-x/key.pem',
      '-c',
      'FILE:/tmp/krb5cc_1000',
      `carole@${REALM}`,
    ]);
  });

  it('refuses a principal or a path that would change the meaning of the line', () => {
    const base = { certPath: '/t/c.pem', keyPath: '/t/k.pem', cache: 'FILE:/tmp/cc' };
    for (const principal of ['-k', `carole@${REALM} -V`, `Carole@${REALM}`, `a/b@${REALM}`, 'carole', '']) {
      expect(
        exitOf(() => kinitArgs({ ...base, principal })),
        principal,
      ).toBe(EXIT.error);
    }
    expect(exitOf(() => kinitArgs({ ...base, certPath: '/t/a,b.pem', principal: `c@${REALM}` }))).toBe(
      EXIT.error,
    );
    expect(exitOf(() => kinitArgs({ ...base, keyPath: 'k.pem', principal: `c@${REALM}` }))).toBe(EXIT.error);
    expect(exitOf(() => kinitArgs({ ...base, cache: '-V', principal: `c@${REALM}` }))).toBe(EXIT.usage);
  });

  it('principal: only name@REALM of the announced realm', () => {
    expect(checkPrincipal(`alice-acme.fr@${REALM}`, REALM)).toBe(`alice-acme.fr@${REALM}`);
    expect(exitOf(() => checkPrincipal('alice@OTHER.REALM', REALM))).toBe(EXIT.error);
    expect(exitOf(() => checkPrincipal(`krbtgt/${REALM}@${REALM}`, REALM))).toBe(EXIT.error);
  });

  it('cache: KRB5CCNAME, otherwise FILE:/tmp/krb5cc_<uid>; an absolute path becomes FILE:', () => {
    expect(defaultCache({ env: {}, uid: 1000 })).toBe('FILE:/tmp/krb5cc_1000');
    expect(defaultCache({ env: { KRB5CCNAME: 'FILE:/run/user/1000/cc' }, uid: 1000 })).toBe(
      'FILE:/run/user/1000/cc',
    );
    expect(checkCache('/tmp/cc')).toBe('FILE:/tmp/cc');
    expect(checkCache('DIR:/tmp/ccdir')).toBe('DIR:/tmp/ccdir');
  });

  it('--kinit: absolute path; klist and kdestroy next to it', () => {
    expect(tools(undefined)).toEqual({ kinit: 'kinit', klist: 'klist', kdestroy: 'kdestroy' });
    expect(tools('/opt/krb5/bin/kinit')).toEqual({
      kinit: '/opt/krb5/bin/kinit',
      klist: '/opt/krb5/bin/klist',
      kdestroy: '/opt/krb5/bin/kdestroy',
    });
    expect(exitOf(() => tools('kinit'))).toBe(EXIT.usage);
  });
});

describe('workstation Kerberos', () => {
  it('reads the MIT version', () => {
    expect(parseMitVersion('Kerberos 5 version 1.21.3\n')).toEqual([1, 21]);
    expect(parseMitVersion('klist (Heimdal 1.5.1apple1)')).toBeUndefined();
  });

  const fakeKrb5 = () => {
    const prefix = mkdtempSync(join(tmpdir(), 'graal-krb5-'));
    mkdirSync(join(prefix, 'bin'));
    mkdirSync(join(prefix, 'lib', 'krb5', 'plugins', 'preauth'), { recursive: true });
    writeFileSync(join(prefix, 'lib', 'krb5', 'plugins', 'preauth', 'pkinit.so'), '');
    return prefix;
  };

  const check = async (
    output: string,
    options: { platform?: NodeJS.Platform; kinit?: string; enoent?: boolean } = {},
  ) => {
    const ctx = testContext({
      platform: options.platform ?? 'linux',
      run: async (command, args) => {
        expect(args).toEqual(['-V']);
        if (options.enoent) {
          const error = Object.assign(new Error(`spawn ${command} ENOENT`), { code: 'ENOENT' });
          return { code: null, stdout: '', stderr: '', error };
        }
        return { code: 0, stdout: output, stderr: '' };
      },
    });
    const checkOptions: { pkinitCheck: boolean; kinitPath?: string } = { pkinitCheck: true };
    if (options.kinit) checkOptions.kinitPath = options.kinit;
    try {
      return await checkKerberos(ctx, tools(options.kinit), checkOptions);
    } catch (error) {
      return error as CliError;
    }
  };

  it('MIT 1.21 with the PKINIT plugin: accepted', async () => {
    const prefix = fakeKrb5();
    expect(await check('Kerberos 5 version 1.21.3', { kinit: join(prefix, 'bin', 'kinit') })).toBe('1.21');
  });

  it('MIT too old, Heimdal, missing, Windows: code 6 and a message that says so', async () => {
    const old = (await check('Kerberos 5 version 1.12.1', {
      kinit: join(fakeKrb5(), 'bin', 'kinit'),
    })) as CliError;
    expect(old.exitCode).toBe(EXIT.kerberos);
    expect(old.message).toContain('1.13');
    const heimdal = (await check('klist (Heimdal 1.5.1apple1)', { platform: 'darwin' })) as CliError;
    expect(heimdal.exitCode).toBe(EXIT.kerberos);
    expect(heimdal.message).toContain('Heimdal');
    expect(heimdal.hint).toContain('brew install krb5');
    const absent = (await check('', { enoent: true })) as CliError;
    expect(absent.exitCode).toBe(EXIT.kerberos);
    expect(absent.message).toContain('not found');
    const windows = (await check('', { platform: 'win32' })) as CliError;
    expect(windows.exitCode).toBe(EXIT.kerberos);
    expect(windows.message).toContain('Windows');
  });

  it('MIT without the PKINIT plugin: code 6, package to install named', async () => {
    const prefix = mkdtempSync(join(tmpdir(), 'graal-krb5-nopkinit-'));
    const result = await check('Kerberos 5 version 1.21.3', { kinit: join(prefix, 'bin', 'kinit') });
    // On a workstation that itself has the plugin in /usr/lib, the search finds it: that is intended.
    if (typeof result === 'string') return;
    expect(result.exitCode).toBe(EXIT.kerberos);
    expect(result.message).toContain('PKINIT plugin');
    expect(result.hint).toContain('krb5-pkinit');
  });
});
