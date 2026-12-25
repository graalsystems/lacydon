// SPDX-License-Identifier: Apache-2.0
import type { FieldOption, FormValues } from '@/components/patterns';
import type { ContractInfrastructureFull } from '@/features/admin/infrastructures/infrastructure-api';
import type { KerberosRealm } from '@/features/admin/kerberos/realm-api';
import { KERBEROS_PRINCIPAL } from '@/features/data/connections/connection-forms';
import {
  IDENTITY_CONTENTS,
  KEYTAB_SECRET_LABEL,
  PASSWORD_SECRET_LABEL,
  type IdentityContent,
  type IdentitySource,
  type KerberosIdentity,
  type KerberosIdentityInput,
} from './identity-api';

/**
 * Pure logic of a project's Kerberos identities (ADR 0114, lot K2), tested by `identity-model.test.ts`: fields
 * by source, values ↔ contract, refusals before sending, expiry state, secrets offered by label.
 */

/** Name of an identity: the reference of a connection, like a connection's name. */
export const IDENTITY_NAME = /^[a-z0-9][a-z0-9_-]{0,62}$/u;
/** Below this delay, the DECLARED expiry is flagged "expires soon". */
export const EXPIRY_WARNING_DAYS = 14;
const DAY = 86_400_000;
const DATE = /^(\d{4})-(\d{2})-(\d{2})$/u;

const text = (value: unknown) => (typeof value === 'string' ? value.trim() : '');

/*
 * `cluster-secret` source (ADR 0114, lot K3, served since #954): the PURE rules of the backend's
 * `KerberosClusterSecrets`, replayed before sending. The server remains the judge (runs namespace, shared
 * namespace: only it sees them).
 */
/** A Kubernetes object name (DNS-1123 subdomain), 253 characters at most. */
export const SECRET_NAME = /^[a-z0-9]([-a-z0-9]*[a-z0-9])?(\.[a-z0-9]([-a-z0-9]*[a-z0-9])?)*$/u;
/** A Secret key (`[-._a-zA-Z0-9]`), at most 253 characters, never `.` or `..`. */
export const SECRET_KEY = /^[-._a-zA-Z0-9]{1,253}$/u;
const MAX_SECRET_NAME = 253;
/** What graal slips into the names it creates: a 40-character digest, a UUID, a known suffix. */
const SIG40 = /[0-9a-f]{40}/u;
const UUID = /[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}/u;
const RESERVED_SUFFIXES = ['-run-credentials', '-pull', '-s3', '.credentials.postgresql.acid.zalan.do'];

export type SecretNameProblem = 'format' | 'reserved';

/** `KerberosClusterSecrets#nameProblem`: the shape of a Secret name, then the names graal creates. */
export function secretNameProblem(name: string): SecretNameProblem | undefined {
  if (name.length > MAX_SECRET_NAME || !SECRET_NAME.test(name)) return 'format';
  if (SIG40.test(name) || UUID.test(name) || RESERVED_SUFFIXES.some((suffix) => name.endsWith(suffix)))
    return 'reserved';
  return undefined;
}

export const secretKeyProblem = (key: string): 'format' | undefined =>
  SECRET_KEY.test(key) && key !== '.' && key !== '..' ? undefined : 'format';

/** Why an infrastructure cannot carry an identity's Secret (trusted or not: it does not matter here). */
export type ClusterSecretRefusal = 'notKubernetes' | 'shared' | 'noNamespace';

/**
 * `KerberosClusterSecrets#placementProblem`, reduced to what the console knows: Kubernetes, private, own
 * namespace.
 */
export function clusterSecretRefusal(
  infrastructure: ContractInfrastructureFull,
): ClusterSecretRefusal | undefined {
  if (infrastructure.type !== 'private') return 'shared';
  // The target is shown to the platform administrator only: absent, the server judges.
  const target = infrastructure.target;
  if (!target) return undefined;
  if ((target.type ?? '').toLowerCase() !== 'kubernetes') return 'notKubernetes';
  if (!target.namespace?.trim()) return 'noNamespace';
  return undefined;
}

export type ClusterSecretInfrastructure = {
  id: string;
  name: string;
  namespace: string;
  /**
   * `trusted: false`: cluster written by the organization — admitted for this source, nothing of the platform goes
   * there.
   */
  trusted: boolean;
};

export type ClusterSecretCatalog = {
  selectable: ClusterSecretInfrastructure[];
  refused: { id: string; name: string; reason: ClusterSecretRefusal }[];
};

/** The infrastructures offered for a `cluster-secret` identity, and the discarded ones with their reason. */
export function clusterSecretCatalog(
  infrastructures: readonly ContractInfrastructureFull[] | undefined,
): ClusterSecretCatalog {
  const catalog: ClusterSecretCatalog = { selectable: [], refused: [] };
  for (const infrastructure of infrastructures ?? []) {
    if (!infrastructure.id) continue;
    const name = infrastructure.name?.trim() || infrastructure.id;
    const reason = clusterSecretRefusal(infrastructure);
    if (reason) catalog.refused.push({ id: infrastructure.id, name, reason });
    else
      catalog.selectable.push({
        id: infrastructure.id,
        name,
        namespace: infrastructure.target?.namespace?.trim() ?? '',
        trusted: infrastructure.trusted !== false,
      });
  }
  return catalog;
}

/** The kvno only makes sense for a keytab: delegation tokens have none. */
export const declaresKvno = (values: FormValues) => values['content'] !== 'delegation-token';

/** The i18n key of a source (`cluster-secret` → `clusterSecret`). */
export const sourceKey = (source: IdentitySource | undefined) =>
  source === 'cluster-secret' ? 'clusterSecret' : (source ?? 'keytab');

export type ExpiryState = 'none' | 'ok' | 'soon' | 'expired';

/** Expired, expires soon (< 14 d), upcoming, or not declared; an unreadable date reads "not declared". */
export function expiryState(expiresAt: string | undefined, now: Date): ExpiryState {
  if (!expiresAt) return 'none';
  const at = Date.parse(expiresAt);
  if (Number.isNaN(at)) return 'none';
  if (at <= now.getTime()) return 'expired';
  if (at - now.getTime() < EXPIRY_WARNING_DAYS * DAY) return 'soon';
  return 'ok';
}

/** The principal of a managed identity: that of the project in the managed KDC (`run/<projectId>@<realm>`). */
export const managedPrincipal = (projectId: string, realm: string) => `run/${projectId}@${realm}`;

/** The realm of a principal (`svc@AD.EXAMPLE.COM` → `AD.EXAMPLE.COM`). */
export const realmOfPrincipal = (principal: string | undefined) => {
  const at = (principal ?? '').lastIndexOf('@');
  return at < 0 ? '' : (principal ?? '').slice(at + 1);
};

/** The secrets OFFERED for a source: those of the project, tagged `<label>=true`. */
export function labelledSecrets(
  secrets: readonly { id?: string; name?: string; labels?: Record<string, string> }[],
  projectId: string,
  label: string,
): FieldOption[] {
  return secrets
    .filter((secret): secret is typeof secret & { id: string } => Boolean(secret.id))
    .filter((secret) => secret.labels?.['graal.systems/project'] === projectId)
    .filter((secret) => secret.labels?.[label] === 'true')
    .map((secret) => ({ value: secret.id, label: secret.name ?? secret.id }));
}

export const secretLabelOf = (source: IdentitySource) =>
  source === 'password' ? PASSWORD_SECRET_LABEL : KEYTAB_SECRET_LABEL;

/** The realms an identity can point to: the declared ones (never the projection of the managed KDC). */
export const declaredRealms = (realms: readonly KerberosRealm[] | undefined): FieldOption[] =>
  (realms ?? [])
    .filter((realm) => !realm.managed && realm.id)
    .map((realm) => ({ value: realm.id ?? '', label: realm.name ?? realm.id ?? '' }));

/** `2027-06-30` → `2027-06-30T00:00:00Z`; empty or unreadable → `undefined`. */
export function dateToInstant(value: unknown): string | undefined {
  const match = DATE.exec(text(value));
  if (!match) return undefined;
  const instant = new Date(`${match[0]}T00:00:00Z`);
  return Number.isNaN(instant.getTime()) || instant.toISOString().slice(0, 10) !== match[0]
    ? undefined
    : `${match[0]}T00:00:00Z`;
}
export const instantToDate = (value: string | undefined) => (value ? value.slice(0, 10) : '');

export type IdentityIssue = { path: string; key: string; params?: Record<string, string> };

/** The refusals of a source's form, each under its field (`kerberosK2.identities.form.problems.<key>`). */
export function identityIssues(
  source: IdentitySource,
  values: FormValues,
  context: {
    realms: readonly KerberosRealm[];
    secrets: readonly FieldOption[];
    managedRealm?: string | undefined;
    currentName?: string | undefined;
    /** `cluster-secret`: the OFFERED infrastructures (`clusterSecretCatalog`); absent, not checked here. */
    infrastructures?: readonly FieldOption[] | undefined;
  },
): IdentityIssue[] {
  const issues: IdentityIssue[] = [];
  const name = text(values['name']);
  if (name === '') issues.push({ path: 'name', key: 'required' });
  // Editing: the saved name is accepted as it is.
  else if (name !== context.currentName?.trim() && !IDENTITY_NAME.test(name))
    issues.push({ path: 'name', key: 'name' });
  if (source === 'managed') {
    if (!context.managedRealm) issues.push({ path: 'name', key: 'noKdc' });
    return issues;
  }
  const realm = context.realms.find((candidate) => candidate.id === values['realm'] && !candidate.managed);
  if (!realm) issues.push({ path: 'realm', key: 'required' });
  const principal = text(values['principal']);
  if (principal === '') issues.push({ path: 'principal', key: 'required' });
  else if (!KERBEROS_PRINCIPAL.test(principal)) issues.push({ path: 'principal', key: 'principal' });
  else if (realm?.name && realmOfPrincipal(principal) !== realm.name)
    issues.push({ path: 'principal', key: 'principalRealm', params: { realm: realm.name } });
  if (source === 'keytab' || source === 'password') {
    if (!context.secrets.some((secret) => secret.value === values['secret']))
      issues.push({ path: 'secret', key: 'required' });
  }
  if (source === 'cluster-secret') {
    const infrastructure = text(values['infrastructure']);
    if (
      infrastructure === '' ||
      (context.infrastructures !== undefined &&
        !context.infrastructures.some((option) => option.value === infrastructure))
    )
      issues.push({ path: 'infrastructure', key: 'required' });
    const name = text(values['secretName']);
    const nameProblem = name === '' ? undefined : secretNameProblem(name);
    if (name === '') issues.push({ path: 'secretName', key: 'required' });
    else if (nameProblem)
      issues.push({
        path: 'secretName',
        key: nameProblem === 'reserved' ? 'secretNameReserved' : 'secretName',
      });
    const key = text(values['secretKey']);
    if (key === '') issues.push({ path: 'secretKey', key: 'required' });
    else if (secretKeyProblem(key)) issues.push({ path: 'secretKey', key: 'secretKey' });
    const kvno = values['kvno'];
    if (
      declaresKvno(values) &&
      kvno !== undefined &&
      kvno !== null &&
      kvno !== '' &&
      !(typeof kvno === 'number' && Number.isInteger(kvno) && kvno > 0)
    )
      issues.push({ path: 'kvno', key: 'kvno' });
  }
  if (text(values['expiresAt']) !== '' && !dateToInstant(values['expiresAt']))
    issues.push({ path: 'expiresAt', key: 'date' });
  return issues;
}

export function identityValues(identity?: KerberosIdentity): FormValues {
  return {
    name: identity?.name ?? '',
    principal: identity?.principal ?? '',
    realm: identity?.realm_id ?? '',
    secret: identity?.secret_id ?? '',
    infrastructure: identity?.infrastructure_id ?? '',
    secretName: identity?.secret_name ?? '',
    secretKey: identity?.secret_key ?? '',
    content: identity?.content ?? 'keytab',
    kvno: identity?.kvno,
    expiresAt: instantToDate(identity?.expires_at),
  };
}

/** The source's fields, in the contract shape; an empty field is not emitted. */
function sourceFields(
  source: IdentitySource,
  values: FormValues,
): Omit<KerberosIdentityInput, 'name' | 'source'> {
  if (source === 'managed') return {};
  const out: Omit<KerberosIdentityInput, 'name' | 'source'> = {
    principal: text(values['principal']),
    realm_id: text(values['realm']),
  };
  if (source === 'keytab' || source === 'password') out.secret_id = text(values['secret']);
  if (source === 'cluster-secret') {
    out.infrastructure_id = text(values['infrastructure']);
    out.secret_name = text(values['secretName']);
    out.secret_key = text(values['secretKey']);
    // Always emitted (the server stores `keytab` by default): a re-read does not silently remove `/content`.
    out.content = (IDENTITY_CONTENTS.find((known) => known === values['content']) ??
      'keytab') as IdentityContent;
    // The kvno is DECLARED (graal never reads the keytab), and only for a keytab.
    if (declaresKvno(values) && typeof values['kvno'] === 'number') out.kvno = values['kvno'];
  }
  const expires = dateToInstant(values['expiresAt']);
  if (expires) out.expires_at = expires;
  return out;
}

export const toIdentityInput = (source: IdentitySource, values: FormValues): KerberosIdentityInput => ({
  name: text(values['name']),
  source,
  ...sourceFields(source, values),
});

const EDITABLE = [
  'principal',
  'realm_id',
  'secret_id',
  'infrastructure_id',
  'secret_name',
  'secret_key',
  'content',
  'expires_at',
] as const;

/**
 * Definition: the COMPLETE object (`toJsonPatch` compares with the original). The source does not change; a
 * keytab's kvno is OBSERVED (read-only), that of a cluster Secret is declared.
 */
export function toIdentityEdit(identity: KerberosIdentity, values: FormValues): KerberosIdentity {
  const source = identity.source ?? 'keytab';
  // A managed identity: its principal and realm are those of the managed KDC, set by the server.
  if (source === 'managed') return { ...identity, name: text(values['name']) };
  const next: Record<string, unknown> = { ...identity, name: text(values['name']) };
  for (const key of EDITABLE) delete next[key];
  if (source === 'cluster-secret') delete next['kvno'];
  return { ...next, ...sourceFields(source, values) } as KerberosIdentity;
}
