// SPDX-License-Identifier: Apache-2.0
import { ApiError } from '@graal/api';
import type { TFunction } from 'i18next';
import { describe, expect, it } from 'vitest';
import type { ContractInfrastructureFull } from '@/features/admin/infrastructures/infrastructure-api';
import {
  cliCommands,
  defaultRealm,
  isKdcMissing,
  isKerberosRefusal,
  kdcInfrastructureCatalog,
  kdcState,
  kerberosFailure,
  memberOfSubject,
  principalActions,
  principalSortValue,
  REALM,
  servicePrincipalProblem,
} from './kerberos-model';

const error = (status: number, code: string) => new ApiError(status, { code, message: 'm' });
const t = ((key: string) => key) as unknown as TFunction;

describe('Kerberos géré (ADR 0114, KG2e) — logique de l’écran', () => {
  it('le realm par défaut est celui du serveur, et le motif du serveur', () => {
    expect(defaultRealm('energie-demo')).toBe('ENERGIE-DEMO.GRAAL');
    expect(REALM.test(defaultRealm('energie-demo'))).toBe(true);
    expect(REALM.test('energie.graal')).toBe(false);
    expect(REALM.test('-ACME')).toBe(false);
  });

  it('un principal de service : <service>/<hôte>, HTTP seul en majuscules, noms réservés refusés', () => {
    expect(servicePrincipalProblem('hive/metastore.energie.internal')).toBeUndefined();
    expect(servicePrincipalProblem('HTTP/superset.energie.internal')).toBeUndefined();
    expect(servicePrincipalProblem('Hive/metastore')).toBe('format');
    expect(servicePrincipalProblem('hive@REALM')).toBe('format');
    expect(servicePrincipalProblem('hive/metastore@ENERGIE-DEMO.GRAAL')).toBe('format');
    for (const reserved of ['krbtgt/ENERGIE', 'kadmin/admin', 'kiprop/host', 'K/M', 'run/prj_conso'])
      expect(servicePrincipalProblem(reserved), reserved).toBe('reserved');
  });

  it('le KDC ne vit que sur une infrastructure Kubernetes fiable, privée, à namespace propre', () => {
    const base = {
      target: { type: 'kubernetes', namespace: 'graal-kerberos' },
      trusted: true,
      type: 'private',
    };
    const catalog = kdcInfrastructureCatalog([
      { ...base, id: 'ok', name: 'kerberos-energie' },
      { ...base, id: 'shared', name: 'graal-run', type: 'kubernetes' },
      { ...base, id: 'untrusted', name: 'client', trusted: false },
      { ...base, id: 'nons', name: 'sans-ns', target: { type: 'kubernetes' } },
      { ...base, id: 'vm', name: 'vm', target: { type: 'docker' } },
    ] as ContractInfrastructureFull[]);
    expect(catalog.selectable).toEqual([{ id: 'ok', name: 'kerberos-energie', namespace: 'graal-kerberos' }]);
    expect(catalog.refused.map((item) => [item.id, item.reason])).toEqual([
      ['shared', 'shared'],
      ['untrusted', 'untrusted'],
      ['nons', 'noNamespace'],
      ['vm', 'notKubernetes'],
    ]);
  });

  it('un état inconnu du contrat se lit « unknown »', () => {
    expect(kdcState('running')).toBe('running');
    expect(kdcState('degraded')).toBe('unknown');
    expect(kdcState(undefined)).toBe('unknown');
  });

  it('les gestes par sorte : keytab et nouvelle clé d’un service seulement ; un membre se révoque ; un run, rien', () => {
    expect(principalActions('service')).toEqual({
      keytab: true,
      rotate: true,
      remove: true,
      revoke: false,
      restore: false,
    });
    expect(principalActions('user')).toEqual({
      keytab: false,
      rotate: false,
      remove: false,
      revoke: true,
      restore: false,
    });
    // KG2c : un membre révoqué se rétablit, il ne se révoque pas deux fois.
    expect(principalActions('user', true)).toEqual({
      keytab: false,
      rotate: false,
      remove: false,
      revoke: false,
      restore: true,
    });
    expect(principalActions('run')).toEqual({
      keytab: false,
      rotate: false,
      remove: false,
      revoke: false,
      restore: false,
    });
  });

  it('ordre : membres actifs, membres révoqués, services, runs', () => {
    const sorted = [
      { kind: 'run' as const, name: 'run/p' },
      { kind: 'service' as const, name: 'hive/h' },
      { kind: 'user' as const, name: 'zoe' },
      { kind: 'user' as const, name: 'bob', retired: true },
      { kind: 'user' as const, name: 'alice' },
    ].sort((a, b) => principalSortValue(a).localeCompare(principalSortValue(b)));
    expect(sorted.map((item) => item.name)).toEqual(['alice', 'zoe', 'bob', 'hive/h', 'run/p']);
  });

  it('un principal de membre se rattache par `remote_user_id` (le sub), jamais par le nom', () => {
    const members = [
      { id: 'usr_a', username: 'alice', remote_user_id: 'sub-a' },
      { id: 'usr_b', username: 'bob', remote_user_id: 'sub-b' },
    ];
    expect(memberOfSubject(members, 'sub-b')?.id).toBe('usr_b');
    expect(memberOfSubject(members, 'alice')).toBeUndefined();
    expect(memberOfSubject(members, undefined)).toBeUndefined();
  });

  it('les commandes de la CLI pour CE locataire, sans jeton ni secret', () => {
    const text = cliCommands('https://app.graal.systems', 'energie-demo');
    expect(text.split('\n')).toEqual([
      'graal login --url https://app.graal.systems --tenant energie-demo',
      'eval "$(graal kinit)"',
      'klist',
    ]);
  });

  it('les refus prévus de la carte du membre sont des états, pas des pannes', () => {
    expect(isKerberosRefusal(error(404, 'KERBEROS_KDC_NOT_FOUND'))).toBe('noKdc');
    expect(isKerberosRefusal(error(409, 'KERBEROS_SSO_USERS_DISABLED'))).toBe('ssoOff');
    expect(isKerberosRefusal(error(403, 'UNAUTHORIZED'))).toBe('notHuman');
    expect(isKerberosRefusal(error(400, 'KERBEROS_USER_NAME_INVALID'))).toBe('nameInvalid');
    expect(isKerberosRefusal(error(501, 'feature_disabled'))).toBe('unavailable');
    expect(isKerberosRefusal(error(500, 'INTERNAL_ERROR'))).toBeUndefined();
    expect(isKerberosRefusal(new Error('réseau'))).toBeUndefined();
  });

  it('un refus nommé est traduit par son code ; le 404 du KDC propose la création', () => {
    expect(kerberosFailure(t, error(409, 'KERBEROS_USER_LIMIT'))).toBe('kerberos.codes.KERBEROS_USER_LIMIT');
    expect(kerberosFailure(t, error(501, 'feature_disabled'))).toBe('kerberos.codes.feature_disabled');
    expect(isKdcMissing(error(404, 'KERBEROS_KDC_NOT_FOUND'))).toBe(true);
    expect(isKdcMissing(error(404, 'KERBEROS_PRINCIPAL_NOT_FOUND'))).toBe(false);
  });
});
