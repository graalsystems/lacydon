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
 * Cas du test de contrat des realms et identités Kerberos (ADR 0114, lot K2 ; PR 4 du plan K2/K3), ajoutés à `CASES`
 * par `handlers.contract.test.ts`. Chaque handler de `kerberos-k2-handlers.ts` y est exercé ; les corps de requête
 * sont ceux que produit l'écran (`realm-model.ts`, `identity-model.ts`), validés contre `KerberosRealm`,
 * `KerberosIdentity` et le JSON Patch du contrat. Le 501 nommé (`graal.mock.kerberos-k2 = off`) est celui que sert
 * le backend tant que la PR 2 n'est pas fusionnée ; la source `cluster-secret` est servie (lot K3, #954).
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
/** La keytab d'une identité : un secret du projet étiqueté (la graine `demo` d'`access-db` n'est pas posée ici). */
const withKeytab = () => {
  seeded();
  accessDb.createSecret({
    name: 'KRB_NEW_KEYTAB',
    data: 'valeur-factice-keytab',
    labels: {
      'graal.systems/project': PROJECT,
      'graal.systems/kerberos-keytab': 'true',
      'graal.systems/kerberos-realm': 'AD.ENERGIE.FR',
    },
  });
};

/** Lot K3 : les clusters du client d'`energie-demo` (`db.ts`, `CLIENT_CLUSTER_INFRASTRUCTURES`) suivent le scénario. */
const withClusters = () => {
  seeded();
  sessionStorage.setItem('graal.mock.kerberos-k2', 'demo');
};
/** Le corps que produit l'écran pour une identité `cluster-secret` (`identity-model.ts`). */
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
    { name: 'K2 realms : liste', method: 'GET', path: '/kerberos/realms', setup: seeded, status: 200 },
    {
      name: 'K2 realms : liste avec la projection du KDC géré',
      method: 'GET',
      path: '/kerberos/realms',
      setup: () => {
        seeded();
        seedKerberos(TENANT, demoKerberos());
      },
      status: 200,
    },
    {
      name: 'K2 realms : 501 nommé (avant la PR 2)',
      method: 'GET',
      path: '/kerberos/realms',
      setup: off,
      status: 501,
    },
    {
      name: 'K2 realms : déclarer',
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
      name: 'K2 realms : déclarer un nom déjà pris (409)',
      method: 'POST',
      path: '/kerberos/realms',
      body: toRealmInput({ ...realmValues(), name: 'AD.ENERGIE.FR', kdcs: ['dc9.ad.energie.fr'] }),
      contentType: REALM_TYPE,
      setup: seeded,
      status: 409,
    },
    {
      name: 'K2 realms : déclarer le realm du KDC géré (409)',
      method: 'POST',
      path: '/kerberos/realms',
      body: toRealmInput({ ...realmValues(), name: 'KDC.ENERGIE.FR', kdcs: ['kdc.example.fr'] }),
      contentType: REALM_TYPE,
      // Un KDC géré au realm choisi (hors *.GRAAL, réservé : 400) ; son nom ne se déclare pas une seconde fois.
      setup: () => {
        const kerberos = demoKerberos();
        if (kerberos.kdc) kerberos.kdc.realm = 'KDC.ENERGIE.FR';
        seedKerberos(TENANT, kerberos);
      },
      status: 409,
    },
    {
      // Hors schéma exprès (durée sous le plancher) : pas de `contentType`, le corps n'est pas validé.
      name: 'K2 realms : durée sous 300 s (400 nommé)',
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
    { name: 'K2 realms : inconnu (404)', method: 'GET', path: '/kerberos/realms/rlm_absent', status: 404 },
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
      name: 'K2 realms : modifier le realm du KDC géré (400)',
      method: 'PATCH',
      path: '/kerberos/realms/kdc_energie',
      body: [{ op: 'replace', path: '/kdcs', value: ['autre.kdc'] }],
      contentType: PATCH_TYPE,
      setup: () => seedKerberos(TENANT, demoKerberos()),
      status: 400,
    },
    {
      name: 'K2 realms : supprimer un realm désigné (409)',
      method: 'DELETE',
      path: '/kerberos/realms/rlm_ad',
      setup: seeded,
      status: 409,
    },
    {
      name: 'K2 realms : supprimer',
      method: 'DELETE',
      path: '/kerberos/realms/rlm_ad',
      setup: () => seedKerberosK2(TENANT, { realms: demoK2().realms, identities: [] }),
      status: 204,
    },

    // --- identités ----------------------------------------------------------------------------------------------
    { name: 'K2 identités : liste', method: 'GET', path: IDENTITIES, setup: seeded, status: 200 },
    {
      name: 'K2 identités : 501 nommé (avant la PR 2)',
      method: 'GET',
      path: IDENTITIES,
      setup: off,
      status: 501,
    },
    {
      name: 'K2 identités : créer (keytab)',
      method: 'POST',
      path: IDENTITIES,
      body: toIdentityInput('keytab', {
        ...identityValues(),
        name: 'svc-nouveau',
        realm: 'rlm_ad',
        principal: 'svc-nouveau@AD.ENERGIE.FR',
        secret: 'sec_krb_new_keytab',
        expiresAt: '2027-06-30',
      }),
      contentType: IDENTITY_TYPE,
      setup: withKeytab,
      status: 201,
    },
    {
      name: 'K2 identités : créer (KDC géré)',
      method: 'POST',
      path: IDENTITIES,
      body: toIdentityInput('managed', { ...identityValues(), name: 'run-projet' }),
      contentType: IDENTITY_TYPE,
      setup: () => {
        seeded();
        seedKerberos(TENANT, demoKerberos());
      },
      status: 201,
    },
    {
      name: 'K2 identités : KDC géré absent (400 nommé)',
      method: 'POST',
      path: IDENTITIES,
      body: toIdentityInput('managed', { ...identityValues(), name: 'run-projet' }),
      contentType: IDENTITY_TYPE,
      status: 400,
    },
    {
      name: 'K3 identités : Secret du cluster, keytab (201, kvno déclaré)',
      method: 'POST',
      path: IDENTITIES,
      body: clusterSecret({ kvno: 3 }),
      contentType: IDENTITY_TYPE,
      setup: withClusters,
      status: 201,
    },
    {
      name: 'K3 identités : Secret du cluster, jetons de délégation (201)',
      method: 'POST',
      path: IDENTITIES,
      body: clusterSecret({ name: 'svc-jetons', content: 'delegation-token', secretKey: 'tokens' }),
      contentType: IDENTITY_TYPE,
      setup: withClusters,
      status: 201,
    },
    {
      name: 'K3 identités : namespace des runs (400 nommé)',
      method: 'POST',
      path: IDENTITIES,
      body: clusterSecret({ infrastructure: 'inf_prive_runs_energie' }),
      contentType: IDENTITY_TYPE,
      setup: withClusters,
      status: 400,
    },
    {
      name: 'K3 identités : nom de Secret que graal crée (400 nommé)',
      method: 'POST',
      path: IDENTITIES,
      body: clusterSecret({ secretName: 'run-abc-run-credentials' }),
      contentType: IDENTITY_TYPE,
      setup: withClusters,
      status: 400,
    },
    {
      name: 'K3 identités : sans /infrastructure/edit (403)',
      method: 'POST',
      path: IDENTITIES,
      body: clusterSecret({ infrastructure: 'inf_cluster_lecture_energie' }),
      contentType: IDENTITY_TYPE,
      setup: withClusters,
      status: 403,
    },
    {
      name: 'K2 identités : nom déjà pris (409)',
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
      name: 'K2 identités : une identité',
      method: 'GET',
      path: `${IDENTITIES}/kid_svc_graal`,
      setup: seeded,
      status: 200,
    },
    { name: 'K2 identités : inconnue (404)', method: 'GET', path: `${IDENTITIES}/kid_absent`, status: 404 },
    {
      name: 'K2 identités : modifier (JSON Patch)',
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
          data: 'valeur-factice',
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
      name: 'K2 identités : supprimer une identité désignée (409)',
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
      name: 'K2 identités : supprimer',
      method: 'DELETE',
      path: `${IDENTITIES}/kid_lac_ingest`,
      setup: seeded,
      status: 204,
    },

    // --- connexions : `kerberos_identity_id` ------------------------------------------------------------------------
    {
      name: 'K2 connexion : HDFS qui désigne une identité',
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
      name: 'K2 connexion : identité ET ancien mode (400)',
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
      name: 'K2 connexion : identité non servie (501 nommé)',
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
