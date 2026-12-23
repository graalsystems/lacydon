// SPDX-License-Identifier: Apache-2.0
import { toJsonPatch } from '@graal/api';
import type { KerberosRealm } from '@/features/admin/kerberos/realm-api';
import { realmValues, toRealmEdit, toRealmInput } from '@/features/admin/kerberos/realm-model';
import type { KerberosIdentity } from '@/features/data/kerberos-identities/identity-api';
import {
  identityValues,
  toIdentityEdit,
  toIdentityInput,
} from '@/features/data/kerberos-identities/identity-model';
import { accessDb } from './access-db';
import { demoKerberos, seedKerberos } from './kerberos-handlers';
import { demoK2, seedKerberosK2 } from './kerberos-k2-handlers';
import { connectionDb } from './l07-db';

/**
 * Contract test cases of Kerberos realms and identities (ADR 0114, lot K2; PR 4 of the K2/K3 plan), added to
 * `CASES` by `handlers.contract.test.ts`. Each handler of `kerberos-k2-handlers.ts` is exercised there; the
 * request bodies are those the screen produces (`realm-model.ts`, `identity-model.ts`), validated against
 * `KerberosRealm`, `KerberosIdentity` and the contract's JSON Patch. The explicit 501
 * (`graal.mock.kerberos-k2 = off`) is the one the backend serves as long as PR 2 is not merged; the
 * `cluster-secret` source is served (lot K3, #954).
 */
export type KerberosK2Case = {
  name: string;
  method: 'GET' | 'POST' | 'PUT' | 'PATCH' | 'DELETE';
  path: string;
  body?: unknown;
  contentType?: string;
  setup?: () => void;
  status: number;
};

const TENANT = 'energie-demo';
const PROJECT = 'prj_conso';
const REALM_TYPE = 'application/vnd.graal.systems.v1.kerberos-realm+json';
const IDENTITY_TYPE = 'application/vnd.graal.systems.v1.kerberos-identity+json';
const PATCH_TYPE = 'application/json-patch+json';
const IDENTITIES = `/projects/${PROJECT}/kerberos-identities`;

const seeded = () => seedKerberosK2(TENANT, demoK2());
const off = () => sessionStorage.setItem('graal.mock.kerberos-k2', 'off');
/** The keytab of an identity: a labeled project secret (the `demo` seed of `access-db` is not set here). */
const withKeytab = () => {
  seeded();
  accessDb.createSecret({
    name: 'KRB_NEW_KEYTAB',
    data: 'dummy-value-keytab',
    labels: {
      'graal.systems/project': PROJECT,
      'graal.systems/kerberos-keytab': 'true',
      'graal.systems/kerberos-realm': 'AD.ENERGIE.FR',
    },
  });
};

/**
 * Lot K3: the customer clusters of `energie-demo` (`db.ts`, `CLIENT_CLUSTER_INFRASTRUCTURES`) follow the
 * scenario.
 */
const withClusters = () => {
  seeded();
  sessionStorage.setItem('graal.mock.kerberos-k2', 'demo');
};
/** The body the screen produces for a `cluster-secret` identity (`identity-model.ts`). */
const clusterSecret = (values: Record<string, unknown>) =>
  toIdentityInput('cluster-secret', {
    ...identityValues(),
    name: 'svc-cluster',
    realm: 'rlm_ad',
    principal: 'svc-cluster@AD.ENERGIE.FR',
    infrastructure: 'inf_cluster_client_energie',
    secretName: 'svc-cluster-keytab',
    secretKey: 'keytab',
    ...values,
  });

const realm = demoK2().realms[0]! as KerberosRealm;
const identity = demoK2().identities[0]! as KerberosIdentity;

export function kerberosK2Cases(): KerberosK2Case[] {
  return [
    // --- realms -------------------------------------------------------------------------------------------------
    { name: 'K2 realms : list', method: 'GET', path: '/kerberos/realms', setup: seeded, status: 200 },
    {
      name: 'K2 realms: list with the projection of the managed KDC',
      method: 'GET',
      path: '/kerberos/realms',
      setup: () => {
        seeded();
        seedKerberos(TENANT, demoKerberos());
      },
      status: 200,
    },
    {
      name: 'K2 realms: explicit 501 (before PR 2)',
      method: 'GET',
      path: '/kerberos/realms',
      setup: off,
      status: 501,
    },
    {
      name: 'K2 realms: declare',
      method: 'POST',
      path: '/kerberos/realms',
      body: toRealmInput({
        ...realmValues(),
        name: 'MIT.ENERGIE.FR',
        kdcs: ['kdc.mit.energie.fr:88'],
        enctype_0: true,
        domainRealm: ['.mit.energie.fr'],
        capaths: [{ target: 'AD.ENERGIE.FR', via: '.' }],
        ticketLifetime: 3600,
      }),
      contentType: REALM_TYPE,
      status: 201,
    },
    {
      name: 'K2 realms: declare a name already taken (409)',
      method: 'POST',
      path: '/kerberos/realms',
      body: toRealmInput({ ...realmValues(), name: 'AD.ENERGIE.FR', kdcs: ['dc9.ad.energie.fr'] }),
      contentType: REALM_TYPE,
      setup: seeded,
      status: 409,
    },
    {
      name: 'K2 realms: declare the managed KDC’s realm (409)',
      method: 'POST',
      path: '/kerberos/realms',
      body: toRealmInput({ ...realmValues(), name: 'KDC.ENERGIE.FR', kdcs: ['kdc.example.fr'] }),
      contentType: REALM_TYPE,
      // A managed KDC with the chosen realm (outside *.GRAAL, reserved: 400); its name is not declared a second time.
      setup: () => {
        const kerberos = demoKerberos();
        if (kerberos.kdc) kerberos.kdc.realm = 'KDC.ENERGIE.FR';
        seedKerberos(TENANT, kerberos);
      },
      status: 409,
    },
    {
      // Deliberately off-schema (duration below the floor): no `contentType`, the body is not validated.
      name: 'K2 realms: lifetime under 300 s (explicit 400)',
      method: 'POST',
      path: '/kerberos/realms',
      body: { name: 'COURT.ENERGIE.FR', kdcs: ['kdc.court.fr'], ticket_lifetime: 60 },
      status: 400,
    },
    {
      name: 'K2 realms : un realm',
      method: 'GET',
      path: '/kerberos/realms/rlm_ad',
      setup: seeded,
      status: 200,
    },
    { name: 'K2 realms : unknown (404)', method: 'GET', path: '/kerberos/realms/rlm_absent', status: 404 },
    {
      name: 'K2 realms : modifier (JSON Patch)',
      method: 'PATCH',
      path: '/kerberos/realms/rlm_ad',
      body: toJsonPatch(realm, toRealmEdit(realm, { ...realmValues(realm), kdcs: ['dc3.ad.energie.fr'] })),
      contentType: PATCH_TYPE,
      setup: seeded,
      status: 200,
    },
    {
      name: 'K2 realms: edit the managed KDC’s realm (400)',
      method: 'PATCH',
      path: '/kerberos/realms/kdc_energie',
      body: [{ op: 'replace', path: '/kdcs', value: ['other.kdc'] }],
      contentType: PATCH_TYPE,
      setup: () => seedKerberos(TENANT, demoKerberos()),
      status: 400,
    },
    {
      name: 'K2 realms: delete a referenced realm (409)',
      method: 'DELETE',
      path: '/kerberos/realms/rlm_ad',
      setup: seeded,
      status: 409,
    },
    {
      name: 'K2 realms : delete',
      method: 'DELETE',
      path: '/kerberos/realms/rlm_ad',
      setup: () => seedKerberosK2(TENANT, { realms: demoK2().realms, identities: [] }),
      status: 204,
    },

    // --- identities ---------------------------------------------------------------------------------------------
    { name: 'K2 identities: list', method: 'GET', path: IDENTITIES, setup: seeded, status: 200 },
    {
      name: 'K2 identities: explicit 501 (before PR 2)',
      method: 'GET',
      path: IDENTITIES,
      setup: off,
      status: 501,
    },
    {
      name: 'K2 identities: create (keytab)',
      method: 'POST',
      path: IDENTITIES,
      body: toIdentityInput('keytab', {
        ...identityValues(),
        name: 'svc-new',
        realm: 'rlm_ad',
        principal: 'svc-new@AD.ENERGIE.FR',
        secret: 'sec_krb_new_keytab',
        expiresAt: '2027-06-30',
      }),
      contentType: IDENTITY_TYPE,
      setup: withKeytab,
      status: 201,
    },
    {
      name: 'K2 identities: create (managed KDC)',
      method: 'POST',
      path: IDENTITIES,
      body: toIdentityInput('managed', { ...identityValues(), name: 'run-project' }),
      contentType: IDENTITY_TYPE,
      setup: () => {
        seeded();
        seedKerberos(TENANT, demoKerberos());
      },
      status: 201,
    },
    {
      name: 'K2 identities: managed KDC missing (explicit 400)',
      method: 'POST',
      path: IDENTITIES,
      body: toIdentityInput('managed', { ...identityValues(), name: 'run-project' }),
      contentType: IDENTITY_TYPE,
      status: 400,
    },
    {
      name: 'K3 identities: cluster Secret, keytab (201, declared kvno)',
      method: 'POST',
      path: IDENTITIES,
      body: clusterSecret({ kvno: 3 }),
      contentType: IDENTITY_TYPE,
      setup: withClusters,
      status: 201,
    },
    {
      name: 'K3 identities: cluster Secret, delegation tokens (201)',
      method: 'POST',
      path: IDENTITIES,
      body: clusterSecret({ name: 'svc-tokens', content: 'delegation-token', secretKey: 'tokens' }),
      contentType: IDENTITY_TYPE,
      setup: withClusters,
      status: 201,
    },
    {
      name: 'K3 identities: runs namespace (explicit 400)',
      method: 'POST',
      path: IDENTITIES,
      body: clusterSecret({ infrastructure: 'inf_private_runs_energie' }),
      contentType: IDENTITY_TYPE,
      setup: withClusters,
      status: 400,
    },
    {
      name: 'K3 identities: name of a Secret that graal creates (explicit 400)',
      method: 'POST',
      path: IDENTITIES,
      body: clusterSecret({ secretName: 'run-abc-run-credentials' }),
      contentType: IDENTITY_TYPE,
      setup: withClusters,
      status: 400,
    },
    {
      name: 'K3 identities: without /infrastructure/edit (403)',
      method: 'POST',
      path: IDENTITIES,
      body: clusterSecret({ infrastructure: 'inf_cluster_read_energie' }),
      contentType: IDENTITY_TYPE,
      setup: withClusters,
      status: 403,
    },
    {
      name: 'K2 identities: name already taken (409)',
      method: 'POST',
      path: IDENTITIES,
      body: toIdentityInput('keytab', {
        ...identityValues(),
        name: 'svc-graal',
        realm: 'rlm_ad',
        principal: 'svc-graal@AD.ENERGIE.FR',
        secret: 'sec_krb_new_keytab',
      }),
      contentType: IDENTITY_TYPE,
      setup: withKeytab,
      status: 409,
    },
    {
      name: 'K2 identities: one identity',
      method: 'GET',
      path: `${IDENTITIES}/kid_svc_graal`,
      setup: seeded,
      status: 200,
    },
    { name: 'K2 identities: unknown (404)', method: 'GET', path: `${IDENTITIES}/kid_absent`, status: 404 },
    {
      name: 'K2 identities: edit (JSON Patch)',
      method: 'PATCH',
      path: `${IDENTITIES}/kid_svc_graal`,
      body: toJsonPatch(
        identity,
        toIdentityEdit(identity, { ...identityValues(identity), expiresAt: '2027-01-31' }),
      ),
      contentType: PATCH_TYPE,
      setup: () => {
        seeded();
        accessDb.createSecret({
          name: 'KRB_SVC_GRAAL_KEYTAB',
          data: 'dummy-value',
          labels: { 'graal.systems/project': PROJECT, 'graal.systems/kerberos-keytab': 'true' },
        });
        seedKerberosK2(TENANT, {
          ...demoK2(),
          identities: demoK2().identities.map((candidate) =>
            candidate.id === 'kid_svc_graal'
              ? { ...candidate, secret_id: 'sec_krb_svc_graal_keytab' }
              : candidate,
          ),
        });
      },
      status: 200,
    },
    {
      name: 'K2 identities: delete a referenced identity (409)',
      method: 'DELETE',
      path: `${IDENTITIES}/kid_svc_graal`,
      setup: () => {
        seeded();
        connectionDb.create(
          PROJECT,
          { name: 'hdfs-ad', type: 'hdfs', host: 'nn.ad.energie.fr', kerberos_identity_id: 'kid_svc_graal' },
          'Camille Martin',
        );
      },
      status: 409,
    },
    {
      name: 'K2 identities: delete',
      method: 'DELETE',
      path: `${IDENTITIES}/kid_lac_ingest`,
      setup: seeded,
      status: 204,
    },

    // --- connections : `kerberos_identity_id` ------------------------------------------------------------------------
    {
      name: 'K2 connection: HDFS that refers to an identity',
      method: 'POST',
      path: `/projects/${PROJECT}/connections`,
      body: {
        name: 'hdfs-ad',
        type: 'hdfs',
        host: 'nn.ad.energie.fr',
        kerberos_identity_id: 'kid_svc_graal',
      },
      contentType: 'application/json',
      setup: seeded,
      status: 201,
    },
    {
      name: 'K2 connection: identity AND old mode (400)',
      method: 'POST',
      path: `/projects/${PROJECT}/connections`,
      body: {
        name: 'hdfs-ad',
        type: 'hdfs',
        host: 'nn.ad.energie.fr',
        kerberos_identity_id: 'kid_svc_graal',
        kerberos_principal: 'svc@AD.ENERGIE.FR',
      },
      contentType: 'application/json',
      setup: seeded,
      status: 400,
    },
    {
      name: 'K2 connection: identity not served (explicit 501)',
      method: 'POST',
      path: `/projects/${PROJECT}/connections`,
      body: {
        name: 'hdfs-ad',
        type: 'hdfs',
        host: 'nn.ad.energie.fr',
        kerberos_identity_id: 'kid_svc_graal',
      },
      contentType: 'application/json',
      setup: off,
      status: 501,
    },
  ];
}
