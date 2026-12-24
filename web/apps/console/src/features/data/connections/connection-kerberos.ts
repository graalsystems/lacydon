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
 * Conversion of a connection in the OLD Kerberos mode (`kerberos_principal` + `kerberos_kdcs` + keytab in
 * `secret_id`, or `kerberos_managed`) into a project Kerberos identity (ADR 0114, lot K2): pure logic, tested by
 * `connection-kerberos.test.ts`. The action (`connection-kerberos-convert.tsx`) declares the realm if missing,
 * creates the prefilled identity, then PATCHes the connection so that it points to it.
 */

/**
 * The deprecated fields of the connection, or nothing if it is not in the old mode (or already points to an
 * identity).
 */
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

/** A free identity name in the project: `<connection>-kerberos`, then `-2`, `-3`… (at most 63 characters). */
export function convertedName(
  connection: ContractConnection,
  identities: readonly KerberosIdentity[],
): string {
  const base = `${(connection.name ?? 'connection').toLowerCase().replace(/[^a-z0-9_-]+/gu, '-')}`.slice(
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
  /** The realm already declared (by its name), if it exists. */
  realm: KerberosRealm | undefined;
  /** The realm to declare first (name and KDC of the connection), otherwise nothing. */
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

/** The prefilled identity: the connection's keytab (same secret), or the project's principal in the managed KDC. */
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

/** The converted connection (complete object, for `toJsonPatch`): the deprecated fields and the keytab removed. */
export function convertedConnection(connection: ContractConnection, identityId: string): ContractConnection {
  const next: ContractConnection = { ...connection, kerberos_identity_id: identityId };
  delete next.kerberos_principal;
  delete next.kerberos_kdcs;
  delete next.kerberos_managed;
  delete next.secret_id;
  return next;
}

/** A kerberizable type (HDFS, Hive metastore, Kafka): it points to a Kerberos identity. */
export const isKerberosType = (type: string | undefined) => KERBEROS_TYPES.some((known) => known === type);
