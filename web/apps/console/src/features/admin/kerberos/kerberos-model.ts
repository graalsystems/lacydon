// SPDX-License-Identifier: Apache-2.0
import { ApiError } from '@graal/api';
import type { TFunction } from 'i18next';
import { classifyError, problemDescription } from '@/components/patterns';
import type { ContractMember } from '@/features/access/access-api';
import type { ContractInfrastructureFull } from '@/features/admin/infrastructures/infrastructure-api';
import { managedRefusal, type ManagedRefusal } from '@/features/data/warehouses/managed-warehouse';
import {
  isKerberosCode,
  KDC_STATES,
  type KdcState,
  type KerberosPrincipal,
  type PrincipalKind,
} from './kerberos-api';

/**
 * Pure logic of the Kerberos screen (ADR 0114, KG2e), tested by `kerberos-model.test.ts`. The patterns are
 * those of the
 * server (`ManagedKdcManager`, `KerberosUserSso`): refusal before the round trip, the server remains the
 * judge.
 */

/** `ManagedKdcRequest.realm` : `^[A-Z0-9][A-Z0-9.-]{0,62}$`. */
export const REALM = /^[A-Z0-9][A-Z0-9.-]{0,62}$/u;

/** The server's default realm: the tenant id in capitals, suffix `.GRAAL`. */
export const defaultRealm = (tenant: string) => `${tenant.toUpperCase()}.GRAAL`;

/** `KerberosPrincipalRequest.name`: `<service>/<host>`, without realm; `HTTP` is the only service in capitals. */
export const SERVICE_PRINCIPAL = /^(HTTP|[a-z][a-z0-9-]{0,30})\/[a-z0-9][a-z0-9.-]{0,200}$/u;
/** Reserved by the server (400 `KERBEROS_KDC_INVALID`). */
const RESERVED_SERVICES = ['krbtgt', 'kadmin', 'kiprop', 'K', 'run'];

export type ServicePrincipalProblem = 'format' | 'reserved';

export function servicePrincipalProblem(name: string): ServicePrincipalProblem | undefined {
  const service = name.split('/', 1)[0] ?? '';
  if (RESERVED_SERVICES.includes(service)) return 'reserved';
  if (!SERVICE_PRINCIPAL.test(name)) return 'format';
  return undefined;
}

export type KdcInfrastructureCatalog = {
  selectable: { id: string; name: string; namespace: string }[];
  refused: { id: string; name: string; reason: ManagedRefusal }[];
};

/**
 * Where a KDC can live: the location rule of managed warehouses (ADR 0114 §1, ADR 0100) — a TRUSTED Kubernetes
 * infrastructure, PRIVATE to the tenant, with its own namespace. The namespace of runs, which the console
 * does not know, is refused
 * by the server (400 `INFRASTRUCTURE_WORKLOAD_UNSUPPORTED`).
 */
export function kdcInfrastructureCatalog(
  infrastructures: ContractInfrastructureFull[] | undefined,
): KdcInfrastructureCatalog {
  const catalog: KdcInfrastructureCatalog = { selectable: [], refused: [] };
  for (const infrastructure of infrastructures ?? []) {
    if (!infrastructure.id) continue;
    const name = infrastructure.name?.trim() || infrastructure.id;
    const reason = managedRefusal(infrastructure);
    if (reason) catalog.refused.push({ id: infrastructure.id, name, reason });
    else
      catalog.selectable.push({
        id: infrastructure.id,
        name,
        namespace: infrastructure.target?.namespace?.trim() ?? '',
      });
  }
  return catalog;
}

/** A state unknown to the contract reads `unknown` (and is displayed as is). */
export const kdcState = (state: string | undefined): KdcState =>
  KDC_STATES.find((known) => known === state) ?? 'unknown';

export const KDC_STATE_TONE: Record<KdcState, 'success' | 'secondary' | 'info' | 'destructive'> = {
  running: 'success',
  starting: 'info',
  stopped: 'secondary',
  failed: 'destructive',
  unknown: 'secondary',
};

/** What an administrator can do with a principal, by kind (ADR 0114 §1, KG2 addendum; restore: KG2c): */
export const principalActions = (kind: PrincipalKind | undefined, retired = false) => ({
  // the keytab of a run is never downloaded, that of a user does not exist (PKINIT, `-nokey`);
  keytab: kind === 'service',
  // a run changes kvno with its project, a user has no key;
  rotate: kind === 'service',
  // a service is removed; a user is REVOKED (their name stays frozen to their `sub`); a run lives with its project.
  remove: kind === 'service',
  revoke: kind === 'user' && !retired,
  // a revoked member is RESTORED (same principal, same name).
  restore: kind === 'user' && retired,
});

/** Display order: users, then services, then runs; by name within each kind. */
const KIND_ORDER: Record<PrincipalKind, number> = { user: 0, service: 1, run: 2 };
/** Order: active members, revoked members, services, runs; by name within each group. */
export const principalSortValue = (principal: KerberosPrincipal) =>
  `${principal.kind ? KIND_ORDER[principal.kind] : 9}${principal.retired ? 1 : 0}:${principal.name ?? ''}`;

/** The member to whom a user principal is frozen (`user_subject` = `remote_user_id`), if known. */
export const memberOfSubject = (members: ContractMember[] | undefined, subject: string | undefined) =>
  subject ? (members ?? []).find((member) => member.remote_user_id === subject) : undefined;

/** The workstation commands for THIS tenant (`web/apps/cli`, KG2d): sign in, then obtain the ticket. */
export function cliCommands(origin: string, tenant: string): string {
  return [`graal login --url ${origin} --tenant ${tenant}`, 'eval "$(graal kinit)"', 'klist'].join('\n');
}

/** File name of the PKINIT authority of a realm (`~/.config/graal/kerberos/<REALM>/ca.pem` for the CLI). */
export const caFileName = (realm: string | undefined) => `${(realm ?? 'kerberos').toLowerCase()}-ca.pem`;
export const krb5FileName = (realm: string | undefined) => `${(realm ?? 'kerberos').toLowerCase()}-krb5.conf`;

/** Text of a failure: the translated named KDC refusal, else the 501, else that of the patterns. */
export function kerberosFailure(t: TFunction, error: unknown): string {
  if (error instanceof ApiError && isKerberosCode(error.code)) return t(`kerberos.codes.${error.code}`);
  if (error instanceof ApiError && error.status === 501) return t('kerberos.codes.feature_disabled');
  return problemDescription(t, classifyError(error), error);
}

/** The KDC does not exist: 404 `KERBEROS_KDC_NOT_FOUND` (the screen then offers to create it). */
export const isKdcMissing = (error: unknown) =>
  error instanceof ApiError && error.status === 404 && error.code === 'KERBEROS_KDC_NOT_FOUND';

/** Why a member's card has nothing to show: each expected refusal of `me/client-config` has its text. */
export type KerberosCardRefusal = 'noKdc' | 'ssoOff' | 'notHuman' | 'nameInvalid' | 'unavailable';

export function isKerberosRefusal(error: unknown): KerberosCardRefusal | undefined {
  if (!(error instanceof ApiError)) return undefined;
  if (error.status === 501) return 'unavailable';
  if (error.status === 403) return 'notHuman';
  if (error.code === 'KERBEROS_KDC_NOT_FOUND') return 'noKdc';
  if (error.code === 'KERBEROS_SSO_USERS_DISABLED') return 'ssoOff';
  if (error.code === 'KERBEROS_USER_NAME_INVALID') return 'nameInvalid';
  return undefined;
}
