// SPDX-License-Identifier: Apache-2.0
import { demoKerberos, seedKerberos } from './kerberos-handlers';

/**
 * Cas du test de contrat du KDC Kerberos géré (ADR 0114, KG2e), ajoutés à `CASES` par `handlers.contract.test.ts`.
 * Chaque handler de `kerberos-handlers.ts` y est exercé ; les corps de requête sont ceux qu'envoie l'écran
 * (`kerberos-api.ts`) et sont validés contre `ManagedKdcRequest`, `ManagedKdcUpdate`, `KerberosPrincipalRequest`.
 */
export type KerberosCase = {
  name: string;
  method: 'GET' | 'POST' | 'PUT' | 'PATCH' | 'DELETE';
  path: string;
  query?: string;
  body?: unknown;
  contentType?: string;
  accept?: string;
  tenant?: string;
  setup?: () => void;
  status: number;
};

const JSON_TYPE = 'application/json';
const TENANT = 'energie-demo';
const withKdc =
  (ssoUsers = true) =>
  () =>
    seedKerberos(TENANT, demoKerberos(ssoUsers));

export function kerberosCases(): KerberosCase[] {
  return [
    { name: 'KDC géré : état', method: 'GET', path: '/kerberos/kdc', setup: withKdc(), status: 200 },
    { name: 'KDC géré : aucun', method: 'GET', path: '/kerberos/kdc', status: 404 },
    {
      name: 'KDC géré : créer sur une infrastructure privée et fiable',
      method: 'POST',
      path: '/kerberos/kdc',
      tenant: 'graal-admin',
      body: { infrastructure_id: 'inf_entrepots_prives', realm: 'GRAAL-ADMIN.GRAAL' },
      contentType: JSON_TYPE,
      status: 201,
    },
    {
      name: 'KDC géré : créer sur le namespace des runs (refus nommé)',
      method: 'POST',
      path: '/kerberos/kdc',
      tenant: 'graal-admin',
      body: { infrastructure_id: 'inf_prive_execution' },
      contentType: JSON_TYPE,
      status: 400,
    },
    {
      name: 'KDC géré : déjà là',
      method: 'POST',
      path: '/kerberos/kdc',
      body: { infrastructure_id: 'inf_kerberos_energie' },
      contentType: JSON_TYPE,
      setup: withKdc(),
      status: 409,
    },
    {
      name: 'KDC géré : ouvrir les tickets par SSO',
      method: 'PATCH',
      path: '/kerberos/kdc',
      body: { sso_users: true },
      contentType: JSON_TYPE,
      setup: withKdc(false),
      status: 200,
    },
    {
      // Hors schéma exprès (un autre champ que `sso_users`) : pas de `contentType`, le corps n'est pas validé.
      name: 'KDC géré : PATCH d’un autre champ (refus nommé)',
      method: 'PATCH',
      path: '/kerberos/kdc',
      body: { sso_users: true, realm: 'AUTRE.GRAAL' },
      setup: withKdc(),
      status: 400,
    },
    { name: 'KDC géré : supprimer', method: 'DELETE', path: '/kerberos/kdc', setup: withKdc(), status: 204 },
    {
      name: 'Kerberos : configuration du poste de l’utilisateur',
      method: 'GET',
      path: '/kerberos/kdc/me/client-config',
      setup: withKdc(),
      status: 200,
    },
    {
      name: 'Kerberos : configuration du poste, SSO fermé',
      method: 'GET',
      path: '/kerberos/kdc/me/client-config',
      setup: withKdc(false),
      status: 409,
    },
    {
      name: 'Kerberos : configuration du poste, aucun KDC',
      method: 'GET',
      path: '/kerberos/kdc/me/client-config',
      status: 404,
    },
    {
      name: 'KDC géré : principaux',
      method: 'GET',
      path: '/kerberos/kdc/principals',
      setup: withKdc(),
      status: 200,
    },
    {
      name: 'KDC géré : principaux, révoqués compris (KG2c)',
      method: 'GET',
      path: '/kerberos/kdc/principals',
      query: 'include_retired=true',
      setup: () => {
        const seeded = demoKerberos();
        seeded.principals = seeded.principals.map((principal) =>
          principal.id === 'kp_yanis' ? { ...principal, retired: true } : principal,
        );
        seedKerberos(TENANT, seeded);
      },
      status: 200,
    },
    {
      name: 'KDC géré : rétablir un membre révoqué (KG2c)',
      method: 'POST',
      path: '/kerberos/kdc/principals/kp_yanis/restore',
      setup: () => {
        const seeded = demoKerberos();
        seeded.principals = seeded.principals.map((principal) =>
          principal.id === 'kp_yanis' ? { ...principal, retired: true } : principal,
        );
        seedKerberos(TENANT, seeded);
      },
      status: 200,
    },
    {
      name: 'KDC géré : rétablir un run (refus nommé)',
      method: 'POST',
      path: '/kerberos/kdc/principals/kp_run/restore',
      setup: withKdc(),
      status: 400,
    },
    {
      name: 'KDC géré : déclarer un principal de service',
      method: 'POST',
      path: '/kerberos/kdc/principals',
      body: { name: 'nn/namenode.energie.internal' },
      contentType: JSON_TYPE,
      setup: withKdc(),
      status: 201,
    },
    {
      name: 'KDC géré : principal de service réservé',
      method: 'POST',
      path: '/kerberos/kdc/principals',
      body: { name: 'krbtgt/ENERGIE-DEMO.GRAAL' },
      contentType: JSON_TYPE,
      setup: withKdc(),
      status: 400,
    },
    {
      name: 'KDC géré : révoquer un utilisateur',
      method: 'DELETE',
      path: '/kerberos/kdc/principals/kp_yanis',
      setup: withKdc(),
      status: 204,
    },
    {
      name: 'KDC géré : principal inconnu',
      method: 'DELETE',
      path: '/kerberos/kdc/principals/kp_inconnu',
      setup: withKdc(),
      status: 404,
    },
    {
      name: 'KDC géré : nouvelle clé d’un service',
      method: 'POST',
      path: '/kerberos/kdc/principals/kp_hive/rotate',
      setup: withKdc(),
      status: 200,
    },
    {
      name: 'KDC géré : keytab d’un service',
      method: 'GET',
      path: '/kerberos/kdc/principals/kp_hive/keytab',
      accept: 'application/octet-stream',
      setup: withKdc(),
      status: 200,
    },
    {
      name: 'KDC géré : keytab d’un run (jamais)',
      method: 'GET',
      path: '/kerberos/kdc/principals/kp_run/keytab',
      accept: 'application/octet-stream',
      setup: withKdc(),
      status: 400,
    },
  ];
}
