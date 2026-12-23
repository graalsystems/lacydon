// SPDX-License-Identifier: Apache-2.0
import { toJsonPatch } from '@graal/api';
import { describe, expect, it } from 'vitest';
import {
  conversionInput,
  conversionPlan,
  convertedConnection,
  convertedName,
  legacyKerberos,
} from './connection-kerberos';

const LEGACY = {
  id: 'cnx_hive_ad',
  name: 'hive-ad',
  type: 'hive-metastore',
  host: 'hms.ad.energie.fr',
  port: 9083,
  secret_id: 'krb-hive-keytab',
  kerberos_principal: 'svc-hive@AD.ENERGIE.FR',
  kerberos_kdcs: ['dc1.ad.energie.fr'],
  kerberos_service_principal: 'hive/_HOST@AD.ENERGIE.FR',
};

describe('connections — converting the old Kerberos mode into an identity (ADR 0114, lot K2)', () => {
  it('the old mode is recognized; a connection already designating an identity, or without Kerberos, is not', () => {
    expect(legacyKerberos(LEGACY)).toEqual({
      managed: false,
      principal: 'svc-hive@AD.ENERGIE.FR',
      realm: 'AD.ENERGIE.FR',
      kdcs: ['dc1.ad.energie.fr'],
      secretId: 'krb-hive-keytab',
    });
    expect(legacyKerberos({ ...LEGACY, kerberos_identity_id: 'kid' })).toBeUndefined();
    expect(legacyKerberos({ name: 'pg', type: 'postgresql' })).toBeUndefined();
    expect(legacyKerberos({ name: 'hdfs', type: 'hdfs', kerberos_managed: true })).toMatchObject({
      managed: true,
    });
  });

  it('the declared realm is reused; if absent, it is declared first with the connection’s KDCs', () => {
    const declared = conversionPlan(LEGACY, [{ id: 'rlm_ad', name: 'AD.ENERGIE.FR', kdcs: ['dc1'] }]);
    expect(declared?.realm?.id).toBe('rlm_ad');
    expect(declared?.realmToCreate).toBeUndefined();
    const missing = conversionPlan(LEGACY, [{ id: 'kdc', name: 'AD.ENERGIE.FR', managed: true }]);
    expect(missing?.realmToCreate).toEqual({ name: 'AD.ENERGIE.FR', kdcs: ['dc1.ad.energie.fr'] });
    expect(conversionInput(declared!, 'hive-ad-kerberos', 'rlm_ad')).toEqual({
      name: 'hive-ad-kerberos',
      source: 'keytab',
      principal: 'svc-hive@AD.ENERGIE.FR',
      realm_id: 'rlm_ad',
      secret_id: 'krb-hive-keytab',
    });
    const managed = conversionPlan({ name: 'hdfs', type: 'hdfs', kerberos_managed: true }, []);
    expect(conversionInput(managed!, 'hdfs-kerberos', undefined)).toEqual({
      name: 'hdfs-kerberos',
      source: 'managed',
    });
  });

  it('a free name in the project', () => {
    expect(convertedName(LEGACY, [])).toBe('hive-ad-kerberos');
    expect(convertedName(LEGACY, [{ name: 'hive-ad-kerberos' }, { name: 'hive-ad-kerberos-2' }])).toBe(
      'hive-ad-kerberos-3',
    );
  });

  it('the connection PATCH: deprecated fields and keytab removed, identity added, service principal kept', () => {
    expect(toJsonPatch(LEGACY, convertedConnection(LEGACY, 'kid_new'))).toEqual([
      { op: 'remove', path: '/secret_id' },
      { op: 'remove', path: '/kerberos_principal' },
      { op: 'remove', path: '/kerberos_kdcs' },
      { op: 'add', path: '/kerberos_identity_id', value: 'kid_new' },
    ]);
  });
});
