// SPDX-License-Identifier: Apache-2.0
import { ApiError, toJsonPatch } from '@graal/api';
import type { TFunction } from 'i18next';
import { describe, expect, it } from 'vitest';
import { k2Failure, k2Reason } from './k2-errors';
import type { KerberosRealm } from './realm-api';
import {
  enctypeField,
  formatLifetime,
  isDomainEntry,
  isKdcAddress,
  managedRealmOf,
  realmIssues,
  realmNameProblem,
  realmSortValue,
  realmValues,
  toRealmEdit,
  toRealmInput,
} from './realm-model';

const t = ((key: string) => key) as unknown as TFunction;
const keys = (issues: { path: string; key: string }[]) => issues.map((issue) => `${issue.path}:${issue.key}`);

describe('Kerberos realms (ADR 0114, lot K2) — name', () => {
  it('capitals only; GRAAL and *.GRAAL reserved; the managed KDC realm and a taken name refused', () => {
    expect(realmNameProblem('AD.ENERGIE.FR')).toBeUndefined();
    expect(realmNameProblem('ad.energie.fr')).toBe('nameFormat');
    expect(realmNameProblem('.AD.FR')).toBe('nameFormat');
    expect(realmNameProblem('GRAAL')).toBe('nameReserved');
    expect(realmNameProblem('ENERGIE-DEMO.GRAAL')).toBe('nameReserved');
    expect(realmNameProblem('KDC.ENERGIE.FR', { managedRealm: 'KDC.ENERGIE.FR' })).toBe('nameManaged');
    expect(realmNameProblem('AD.ENERGIE.FR', { declared: ['AD.ENERGIE.FR'] })).toBe('nameTaken');
  });

  it('KDC: host or host:port (port 1..65535); domain: host or .suffix', () => {
    expect(isKdcAddress('dc1.ad.energie.fr')).toBe(true);
    expect(isKdcAddress('dc1.ad.energie.fr:88')).toBe(true);
    expect(isKdcAddress('dc1:70000')).toBe(false);
    expect(isKdcAddress('http://dc1')).toBe(false);
    expect(isDomainEntry('.ad.energie.fr')).toBe(true);
    expect(isDomainEntry('namenode.lac.internal')).toBe(true);
    expect(isDomainEntry('*.ad.energie.fr')).toBe(false);
  });
});

describe('realms Kerberos — form', () => {
  const valid = {
    ...realmValues(),
    name: 'AD.ENERGIE.FR',
    kdcs: ['dc1.ad.energie.fr', ' dc2.ad.energie.fr:88 ', 'dc1.ad.energie.fr', ''],
  };

  it('creation: 1 to 5 KDCs, durations ≥ 300 s, capaths REALM → REALM or “.”, each under its field', () => {
    expect(realmIssues(valid, { mode: 'create' })).toEqual([]);
    expect(keys(realmIssues({ ...valid, name: '' }, { mode: 'create' }))).toEqual(['name:required']);
    expect(keys(realmIssues({ ...valid, kdcs: [''] }, { mode: 'create' }))).toEqual(['kdcs:required']);
    expect(keys(realmIssues({ ...valid, kdcs: ['a', 'b', 'c', 'd', 'e', 'f'] }, { mode: 'create' }))).toEqual(
      ['kdcs:kdcsMax'],
    );
    expect(keys(realmIssues({ ...valid, ticketLifetime: 120 }, { mode: 'create' }))).toEqual([
      'ticketLifetime:lifetime',
    ]);
    expect(keys(realmIssues({ ...valid, renewLifetime: 300.5 }, { mode: 'create' }))).toEqual([
      'renewLifetime:lifetime',
    ]);
    expect(
      keys(
        realmIssues(
          {
            ...valid,
            capaths: [
              { target: 'ENERGIE-DEMO.GRAAL', via: '.' },
              { target: 'bad', via: '.' },
              { target: 'B.FR', via: 'bad' },
              { target: 'ENERGIE-DEMO.GRAAL', via: 'AD.ENERGIE.FR' },
              { target: '', via: '' },
            ],
          },
          { mode: 'create' },
        ),
      ),
    ).toEqual(['capaths:capathTarget', 'capaths:capathVia', 'capaths:capathDuplicate']);
    expect(keys(realmIssues({ ...valid, domainRealm: ['*.x'] }, { mode: 'create' }))).toEqual([
      'domainRealm:domain',
    ]);
  });

  it('editing: the name is not judged (it does not change)', () => {
    expect(realmIssues({ ...valid, name: 'invalid' }, { mode: 'edit' })).toEqual([]);
  });

  it('to the contract: deduplicated lists, empty fields omitted, checked ciphers only', () => {
    expect(toRealmInput(valid)).toEqual({
      name: 'AD.ENERGIE.FR',
      kdcs: ['dc1.ad.energie.fr', 'dc2.ad.energie.fr:88'],
    });
    expect(
      toRealmInput({
        ...valid,
        [enctypeField('aes256-cts-hmac-sha1-96')]: true,
        domainRealm: ['.ad.energie.fr'],
        capaths: [{ target: 'ENERGIE-DEMO.GRAAL', via: '.' }],
        ticketLifetime: 36_000,
        description: '  Directory  ',
      }),
    ).toEqual({
      name: 'AD.ENERGIE.FR',
      kdcs: ['dc1.ad.energie.fr', 'dc2.ad.energie.fr:88'],
      enctypes: ['aes256-cts-hmac-sha1-96'],
      domain_realm: ['.ad.energie.fr'],
      capaths: { 'ENERGIE-DEMO.GRAAL': '.' },
      ticket_lifetime: 36_000,
      description: 'Directory',
    });
  });

  it('read back then rewritten: no operation; an emptied field is removed, the name and server fields kept', () => {
    const realm: KerberosRealm = {
      id: 'rlm_ad',
      name: 'AD.ENERGIE.FR',
      kdcs: ['dc1.ad.energie.fr'],
      enctypes: ['aes256-cts-hmac-sha1-96'],
      capaths: { 'ENERGIE-DEMO.GRAAL': '.' },
      ticket_lifetime: 36_000,
      owner: 'Camille',
      created: '2026-11-01T00:00:00Z',
    };
    expect(toJsonPatch(realm, toRealmEdit(realm, realmValues(realm)))).toEqual([]);
    expect(
      toJsonPatch(
        realm,
        toRealmEdit(realm, { ...realmValues(realm), ticketLifetime: undefined, capaths: [] }),
      ),
    ).toEqual([
      { op: 'remove', path: '/capaths' },
      { op: 'remove', path: '/ticket_lifetime' },
    ]);
  });

  it('reading: readable durations, declared first, the managed KDC projection flagged', () => {
    expect(formatLifetime(36_000)).toBe('10 h');
    expect(formatLifetime(5_400)).toBe('1 h 30 min');
    expect(formatLifetime(300)).toBe('5 min');
    expect(formatLifetime(undefined)).toBeUndefined();
    const realms: KerberosRealm[] = [
      { id: 'kdc', name: 'A.GRAAL', managed: true },
      { id: 'b', name: 'B.FR' },
      { id: 'a', name: 'A.FR' },
    ];
    expect(
      [...realms].sort((a, b) => realmSortValue(a).localeCompare(realmSortValue(b))).map((r) => r.id),
    ).toEqual(['a', 'b', 'kdc']);
    expect(managedRealmOf(realms)?.id).toBe('kdc');
  });
});

describe('realms and identities — explicit refusals (501, codes, 403)', () => {
  const disabled = (reason: string) =>
    new ApiError(501, { code: 'feature_disabled', message: 'off', reason });

  it('a 501 is read by its reason, never as a failure', () => {
    expect(k2Reason(disabled('kerberos.realms'))).toBe('realms');
    expect(k2Reason(disabled('kerberos.identities'))).toBe('identities');
    expect(k2Reason(disabled('kerberos.identity.cluster-secret'))).toBe('clusterSecret');
    // Lot K3 served (#954): this reason no longer exists in the backend, it reads like any unknown reason.
    expect(k2Reason(disabled('kerberos.identity.delegation-token'))).toBe('unknown');
    expect(k2Reason(disabled('other'))).toBe('unknown');
    expect(k2Reason(new ApiError(404, { code: 'X' }))).toBeUndefined();
    expect(k2Failure(t, disabled('kerberos.identity.cluster-secret'))).toBe(
      'kerberosK2.reasons.clusterSecret.description',
    );
  });

  it('409 in use and 403 translated, never the server’s English text', () => {
    expect(k2Failure(t, new ApiError(409, { code: 'KERBEROS_REALM_IN_USE', message: 'in use' }))).toBe(
      'kerberosK2.codes.KERBEROS_REALM_IN_USE',
    );
    expect(k2Failure(t, new ApiError(409, { code: 'KERBEROS_IDENTITY_IN_USE', message: 'in use' }))).toBe(
      'kerberosK2.codes.KERBEROS_IDENTITY_IN_USE',
    );
    expect(k2Failure(t, new ApiError(403, { code: 'UNAUTHORIZED', message: 'You need…' }))).toBe(
      'kerberosK2.forbidden',
    );
  });
});
