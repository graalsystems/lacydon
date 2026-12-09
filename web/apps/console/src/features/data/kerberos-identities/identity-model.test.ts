// SPDX-License-Identifier: Apache-2.0
import { toJsonPatch } from '@graal/api';
import { describe, expect, it } from 'vitest';
import type { KerberosRealm } from '@/features/admin/kerberos/realm-api';
import type { KerberosIdentity } from './identity-api';
import {
  clusterSecretCatalog,
  dateToInstant,
  declaredRealms,
  expiryState,
  identityIssues,
  identityValues,
  instantToDate,
  labelledSecrets,
  managedPrincipal,
  realmOfPrincipal,
  secretKeyProblem,
  secretNameProblem,
  sourceKey,
  toIdentityEdit,
  toIdentityInput,
} from './identity-model';

const REALMS: KerberosRealm[] = [
  { id: 'rlm_ad', name: 'AD.ENERGIE.FR', kdcs: ['dc1'] },
  { id: 'kdc_energie', name: 'ENERGIE-DEMO.GRAAL', kdcs: ['kdc:88'], managed: true },
];
const SECRETS = [{ value: 'krb-keytab', label: 'KRB_KEYTAB' }];
const keys = (issues: { path: string; key: string }[]) => issues.map((issue) => `${issue.path}:${issue.key}`);
const DAY = 86_400_000;

describe('identités Kerberos (ADR 0114, lot K2) — lecture', () => {
  it('expiration DÉCLARÉE : expirée, expire bientôt (< 14 j), à venir, non déclarée', () => {
    const now = new Date('2026-11-25T12:00:00Z');
    const at = (days: number) => new Date(now.getTime() + days * DAY).toISOString();
    expect(expiryState(undefined, now)).toBe('none');
    expect(expiryState('pas une date', now)).toBe('none');
    expect(expiryState(at(-1), now)).toBe('expired');
    expect(expiryState(at(0), now)).toBe('expired');
    expect(expiryState(at(13.9), now)).toBe('soon');
    expect(expiryState(at(14), now)).toBe('ok');
  });

  it('sources, realms proposés (jamais la projection du KDC géré), principal géré, realm d’un principal', () => {
    expect(sourceKey('cluster-secret')).toBe('clusterSecret');
    expect(sourceKey('password')).toBe('password');
    expect(declaredRealms(REALMS)).toEqual([{ value: 'rlm_ad', label: 'AD.ENERGIE.FR' }]);
    expect(managedPrincipal('prj_conso', 'ENERGIE-DEMO.GRAAL')).toBe('run/prj_conso@ENERGIE-DEMO.GRAAL');
    expect(realmOfPrincipal('nn/host@LAC.INTERNAL')).toBe('LAC.INTERNAL');
    expect(realmOfPrincipal(undefined)).toBe('');
  });

  it('secrets proposés : ceux du projet, portant le label de LEUR source', () => {
    const secrets: { id: string; name: string; labels: Record<string, string> }[] = [
      {
        id: 'a',
        name: 'A',
        labels: { 'graal.systems/project': 'prj', 'graal.systems/kerberos-keytab': 'true' },
      },
      {
        id: 'b',
        name: 'B',
        labels: { 'graal.systems/project': 'prj', 'graal.systems/kerberos-password': 'true' },
      },
      {
        id: 'c',
        name: 'C',
        labels: { 'graal.systems/project': 'autre', 'graal.systems/kerberos-keytab': 'true' },
      },
      { id: 'd', name: 'D', labels: { 'graal.systems/project': 'prj' } },
    ];
    expect(labelledSecrets(secrets, 'prj', 'graal.systems/kerberos-keytab')).toEqual([
      { value: 'a', label: 'A' },
    ]);
    expect(labelledSecrets(secrets, 'prj', 'graal.systems/kerberos-password')).toEqual([
      { value: 'b', label: 'B' },
    ]);
  });

  it('dates : AAAA-MM-JJ ↔ instant UTC ; une date impossible est refusée', () => {
    expect(dateToInstant('2027-06-30')).toBe('2027-06-30T00:00:00Z');
    expect(dateToInstant('2027-02-30')).toBeUndefined();
    expect(dateToInstant('30/06/2027')).toBeUndefined();
    expect(instantToDate('2027-06-30T00:00:00Z')).toBe('2027-06-30');
  });
});

describe('identités Kerberos — formulaire par source', () => {
  const keytab = {
    ...identityValues(),
    name: 'svc-graal',
    realm: 'rlm_ad',
    principal: 'svc-graal@AD.ENERGIE.FR',
    secret: 'krb-keytab',
  };
  const context = { realms: REALMS, secrets: SECRETS, managedRealm: 'ENERGIE-DEMO.GRAAL' };

  it('keytab : realm déclaré, principal de CE realm, secret étiqueté', () => {
    expect(identityIssues('keytab', keytab, context)).toEqual([]);
    expect(keys(identityIssues('keytab', { ...keytab, name: 'Svc Graal' }, context))).toEqual(['name:name']);
    expect(keys(identityIssues('keytab', { ...keytab, realm: 'kdc_energie' }, context))).toEqual([
      'realm:required',
    ]);
    expect(keys(identityIssues('keytab', { ...keytab, principal: 'svc-graal' }, context))).toEqual([
      'principal:principal',
    ]);
    expect(keys(identityIssues('keytab', { ...keytab, principal: 'svc@AUTRE.FR' }, context))).toEqual([
      'principal:principalRealm',
    ]);
    expect(keys(identityIssues('keytab', { ...keytab, secret: 'inconnu' }, context))).toEqual([
      'secret:required',
    ]);
    expect(keys(identityIssues('keytab', { ...keytab, expiresAt: '31/12/2027' }, context))).toEqual([
      'expiresAt:date',
    ]);
    expect(toIdentityInput('keytab', { ...keytab, expiresAt: '2027-06-30' })).toEqual({
      name: 'svc-graal',
      source: 'keytab',
      principal: 'svc-graal@AD.ENERGIE.FR',
      realm_id: 'rlm_ad',
      secret_id: 'krb-keytab',
      expires_at: '2027-06-30T00:00:00Z',
    });
  });

  it('Secret du cluster : infrastructure, nom et clé exigés ; contenu toujours émis ; kvno pour une keytab seulement', () => {
    const cluster = {
      ...identityValues(),
      name: 'svc-cluster',
      realm: 'rlm_ad',
      principal: 'svc-cluster@AD.ENERGIE.FR',
    };
    expect(keys(identityIssues('cluster-secret', cluster, context))).toEqual([
      'infrastructure:required',
      'secretName:required',
      'secretKey:required',
    ]);
    const filled = { ...cluster, infrastructure: 'inf', secretName: 'svc', secretKey: 'keytab', kvno: 3 };
    expect(identityIssues('cluster-secret', filled, context)).toEqual([]);
    expect(keys(identityIssues('cluster-secret', { ...filled, kvno: 0 }, context))).toEqual(['kvno:kvno']);
    expect(toIdentityInput('cluster-secret', filled)).toEqual({
      name: 'svc-cluster',
      source: 'cluster-secret',
      principal: 'svc-cluster@AD.ENERGIE.FR',
      realm_id: 'rlm_ad',
      infrastructure_id: 'inf',
      secret_name: 'svc',
      secret_key: 'keytab',
      content: 'keytab',
      kvno: 3,
    });
    // Des jetons de délégation n'ont pas de kvno : ni contrôlé, ni émis.
    const tokens = { ...filled, content: 'delegation-token', kvno: 0 };
    expect(identityIssues('cluster-secret', tokens, context)).toEqual([]);
    expect(toIdentityInput('cluster-secret', tokens)).toEqual({
      name: 'svc-cluster',
      source: 'cluster-secret',
      principal: 'svc-cluster@AD.ENERGIE.FR',
      realm_id: 'rlm_ad',
      infrastructure_id: 'inf',
      secret_name: 'svc',
      secret_key: 'keytab',
      content: 'delegation-token',
    });
    // Les règles PURES de KerberosClusterSecrets, avant l'envoi.
    expect(
      keys(
        identityIssues(
          'cluster-secret',
          { ...filled, secretName: 'run-1-run-credentials', secretKey: 'a/b' },
          { ...context, infrastructures: [{ value: 'autre', label: 'autre' }] },
        ),
      ),
    ).toEqual(['infrastructure:required', 'secretName:secretNameReserved', 'secretKey:secretKey']);
    expect(keys(identityIssues('cluster-secret', { ...filled, secretName: 'Pas_Un_Nom' }, context))).toEqual([
      'secretName:secretName',
    ]);
  });

  it('Secret du cluster : noms que graal crée, forme d’un nom et d’une clé de Secret', () => {
    expect(secretNameProblem('svc-graal-keytab')).toBeUndefined();
    expect(secretNameProblem('svc.graal')).toBeUndefined();
    expect(secretNameProblem('Svc')).toBe('format');
    expect(secretNameProblem('-svc')).toBe('format');
    expect(secretNameProblem('a'.repeat(254))).toBe('format');
    expect(secretNameProblem(`kdc-${'a'.repeat(40)}-root`)).toBe('reserved');
    expect(secretNameProblem('x-0f5a8a5c-1d2e-3f4a-5b6c-7d8e9f0a1b2c')).toBe('reserved');
    for (const suffix of ['-run-credentials', '-pull', '-s3', '.credentials.postgresql.acid.zalan.do'])
      expect(secretNameProblem(`job${suffix}`)).toBe('reserved');
    expect(secretKeyProblem('svc-graal.keytab')).toBeUndefined();
    expect(secretKeyProblem('.')).toBe('format');
    expect(secretKeyProblem('..')).toBe('format');
    expect(secretKeyProblem('a/b')).toBe('format');
  });

  it('Secret du cluster : infrastructures proposées (Kubernetes, privée, namespace propre ; non fiable admise)', () => {
    const catalog = clusterSecretCatalog([
      {
        id: 'c',
        name: 'cluster-client',
        type: 'private',
        trusted: false,
        target: { type: 'kubernetes', namespace: 'equipe' },
      },
      { id: 'g', name: 'graal-run', type: 'kubernetes', target: { type: 'kubernetes' } },
      { id: 'n', name: 'sans-ns', type: 'private', target: { type: 'kubernetes' } },
      { id: 'b', name: 'baremetal', type: 'private', target: { type: 'baremetal', namespace: 'x' } },
      { name: 'sans-id', type: 'private', target: { type: 'kubernetes', namespace: 'x' } },
    ]);
    expect(catalog.selectable).toEqual([
      { id: 'c', name: 'cluster-client', namespace: 'equipe', trusted: false },
    ]);
    expect(catalog.refused).toEqual([
      { id: 'g', name: 'graal-run', reason: 'shared' },
      { id: 'n', name: 'sans-ns', reason: 'noNamespace' },
      { id: 'b', name: 'baremetal', reason: 'notKubernetes' },
    ]);
  });

  it('KDC géré : le nom seul ; sans KDC géré, refusé avant l’envoi', () => {
    expect(identityIssues('managed', { ...identityValues(), name: 'run-projet' }, context)).toEqual([]);
    expect(
      keys(
        identityIssues(
          'managed',
          { ...identityValues(), name: 'run-projet' },
          { ...context, managedRealm: undefined },
        ),
      ),
    ).toEqual(['name:noKdc']);
    expect(toIdentityInput('managed', { ...identityValues(), name: 'run-projet', principal: 'x@Y' })).toEqual(
      {
        name: 'run-projet',
        source: 'managed',
      },
    );
  });

  it('définition : relue puis réécrite, aucune opération ; le kvno OBSERVÉ d’une keytab n’est jamais écrit', () => {
    const identity: KerberosIdentity = {
      id: 'kid',
      project_id: 'prj',
      name: 'svc-graal',
      principal: 'svc-graal@AD.ENERGIE.FR',
      realm_id: 'rlm_ad',
      source: 'keytab',
      secret_id: 'krb-keytab',
      kvno: 4,
      enctypes_observed: ['aes256-cts-hmac-sha1-96'],
      expires_at: '2027-06-30T00:00:00Z',
    };
    expect(toJsonPatch(identity, toIdentityEdit(identity, identityValues(identity)))).toEqual([]);
    expect(
      toJsonPatch(
        identity,
        toIdentityEdit(identity, { ...identityValues(identity), expiresAt: '', kvno: 9 }),
      ),
    ).toEqual([{ op: 'remove', path: '/expires_at' }]);
    const managed: KerberosIdentity = {
      id: 'kid_run',
      name: 'run',
      source: 'managed',
      principal: 'run/prj@ENERGIE-DEMO.GRAAL',
    };
    expect(
      toJsonPatch(managed, toIdentityEdit(managed, { ...identityValues(managed), name: 'run-2' })),
    ).toEqual([{ op: 'replace', path: '/name', value: 'run-2' }]);
  });
});
