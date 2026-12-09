// SPDX-License-Identifier: Apache-2.0
import type { KerberosRealm } from '@/features/admin/kerberos/realm-api';
import type {
  KerberosIdentity,
  KerberosIdentityInput,
} from '@/features/data/kerberos-identities/identity-api';
import { realmOfPrincipal } from '@/features/data/kerberos-identities/identity-model';
import type { ContractConnection } from './connection-api';
import { KERBEROS_TYPES } from './connection-forms';

/**
 * Conversion d'une connexion de l'ANCIEN mode Kerberos (`kerberos_principal` + `kerberos_kdcs` + keytab en
 * `secret_id`, ou `kerberos_managed`) en identité Kerberos du projet (ADR 0114, lot K2) : logique pure, testée par
 * `connection-kerberos.test.ts`. Le geste (`connection-kerberos-convert.tsx`) déclare le realm s'il manque, crée
 * l'identité préremplie, puis PATCH la connexion pour qu'elle la désigne.
 */

/** Les champs dépréciés de la connexion, ou rien si elle n'est pas en ancien mode (ou désigne déjà une identité). */
export type LegacyKerberos = {
  managed: boolean;
  principal: string;
  realm: string;
  kdcs: string[];
  secretId: string | undefined;
};

export function legacyKerberos(connection: ContractConnection): LegacyKerberos | undefined {
  if (connection.kerberos_identity_id) return undefined;
  if (connection.kerberos_managed === true)
    return { managed: true, principal: '', realm: '', kdcs: [], secretId: undefined };
  const principal = connection.kerberos_principal?.trim() ?? '';
  if (principal === '') return undefined;
  return {
    managed: false,
    principal,
    realm: realmOfPrincipal(principal),
    kdcs: [...(connection.kerberos_kdcs ?? [])],
    secretId: connection.secret_id,
  };
}

/** Un nom d'identité libre dans le projet : `<connexion>-kerberos`, puis `-2`, `-3`… (63 caractères au plus). */
export function convertedName(
  connection: ContractConnection,
  identities: readonly KerberosIdentity[],
): string {
  const base = `${(connection.name ?? 'connexion').toLowerCase().replace(/[^a-z0-9_-]+/gu, '-')}`.slice(
    0,
    50,
  );
  const taken = new Set(identities.map((identity) => identity.name));
  const first = `${base}-kerberos`;
  if (!taken.has(first)) return first;
  for (let index = 2; ; index += 1) {
    const candidate = `${base}-kerberos-${index}`;
    if (!taken.has(candidate)) return candidate;
  }
}

export type ConversionPlan = {
  legacy: LegacyKerberos;
  /** Le realm déjà déclaré (par son nom), s'il existe. */
  realm: KerberosRealm | undefined;
  /** Le realm à déclarer d'abord (nom et KDC de la connexion), sinon rien. */
  realmToCreate: { name: string; kdcs: string[] } | undefined;
};

export function conversionPlan(
  connection: ContractConnection,
  realms: readonly KerberosRealm[],
): ConversionPlan | undefined {
  const legacy = legacyKerberos(connection);
  if (!legacy) return undefined;
  if (legacy.managed) return { legacy, realm: undefined, realmToCreate: undefined };
  const realm = realms.find((candidate) => !candidate.managed && candidate.name === legacy.realm);
  return {
    legacy,
    realm,
    realmToCreate: realm ? undefined : { name: legacy.realm, kdcs: legacy.kdcs },
  };
}

/** L'identité préremplie : la keytab de la connexion (même secret), ou le principal du projet dans le KDC géré. */
export function conversionInput(
  plan: ConversionPlan,
  name: string,
  realmId: string | undefined,
): KerberosIdentityInput {
  if (plan.legacy.managed) return { name, source: 'managed' };
  return {
    name,
    source: 'keytab',
    principal: plan.legacy.principal,
    ...(realmId ? { realm_id: realmId } : {}),
    ...(plan.legacy.secretId ? { secret_id: plan.legacy.secretId } : {}),
  };
}

/** La connexion convertie (objet complet, pour `toJsonPatch`) : les champs dépréciés et la keytab retirés. */
export function convertedConnection(connection: ContractConnection, identityId: string): ContractConnection {
  const next: ContractConnection = { ...connection, kerberos_identity_id: identityId };
  delete next.kerberos_principal;
  delete next.kerberos_kdcs;
  delete next.kerberos_managed;
  delete next.secret_id;
  return next;
}

/** Un type kerbérisable (HDFS, métastore Hive, Kafka) : il désigne une identité Kerberos. */
export const isKerberosType = (type: string | undefined) => KERBEROS_TYPES.some((known) => known === type);
