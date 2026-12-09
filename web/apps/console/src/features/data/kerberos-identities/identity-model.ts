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
 * Logique pure des identités Kerberos d'un projet (ADR 0114, lot K2), testée par `identity-model.test.ts` : champs
 * par source, valeurs ↔ contrat, refus avant l'envoi, état d'expiration, secrets proposés par label.
 */

/** Nom d'une identité : le repère d'une connexion, comme le nom d'une connexion. */
export const IDENTITY_NAME = /^[a-z0-9][a-z0-9_-]{0,62}$/u;
/** Sous ce délai, l'expiration DÉCLARÉE se signale « expire bientôt ». */
export const EXPIRY_WARNING_DAYS = 14;
const DAY = 86_400_000;
const DATE = /^(\d{4})-(\d{2})-(\d{2})$/u;

const text = (value: unknown) => (typeof value === 'string' ? value.trim() : '');

/*
 * Source `cluster-secret` (ADR 0114, lot K3, servie depuis #954) : les règles PURES de `KerberosClusterSecrets` du
 * backend, rejouées avant l'envoi. Le serveur reste le juge (namespace des runs, namespace partagé : lui seul les voit).
 */
/** Un nom d'objet Kubernetes (sous-domaine DNS-1123), 253 caractères au plus. */
export const SECRET_NAME = /^[a-z0-9]([-a-z0-9]*[a-z0-9])?(\.[a-z0-9]([-a-z0-9]*[a-z0-9])?)*$/u;
/** Une clé de Secret (`[-._a-zA-Z0-9]`), 253 caractères au plus, jamais `.` ni `..`. */
export const SECRET_KEY = /^[-._a-zA-Z0-9]{1,253}$/u;
const MAX_SECRET_NAME = 253;
/** Ce que graal glisse dans les noms qu'il crée : une empreinte de 40 caractères, un UUID, un suffixe connu. */
const SIG40 = /[0-9a-f]{40}/u;
const UUID = /[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}/u;
const RESERVED_SUFFIXES = ['-run-credentials', '-pull', '-s3', '.credentials.postgresql.acid.zalan.do'];

export type SecretNameProblem = 'format' | 'reserved';

/** `KerberosClusterSecrets#nameProblem` : la forme d'un nom de Secret, puis les noms que graal crée. */
export function secretNameProblem(name: string): SecretNameProblem | undefined {
  if (name.length > MAX_SECRET_NAME || !SECRET_NAME.test(name)) return 'format';
  if (SIG40.test(name) || UUID.test(name) || RESERVED_SUFFIXES.some((suffix) => name.endsWith(suffix)))
    return 'reserved';
  return undefined;
}

export const secretKeyProblem = (key: string): 'format' | undefined =>
  SECRET_KEY.test(key) && key !== '.' && key !== '..' ? undefined : 'format';

/** Pourquoi une infrastructure ne peut pas porter le Secret d'une identité (fiable ou non : peu importe ici). */
export type ClusterSecretRefusal = 'notKubernetes' | 'shared' | 'noNamespace';

/** `KerberosClusterSecrets#placementProblem`, réduit à ce que la console sait : Kubernetes, privée, namespace propre. */
export function clusterSecretRefusal(
  infrastructure: ContractInfrastructureFull,
): ClusterSecretRefusal | undefined {
  if ((infrastructure.target?.type ?? '').toLowerCase() !== 'kubernetes') return 'notKubernetes';
  if (infrastructure.type !== 'private') return 'shared';
  if (!infrastructure.target?.namespace?.trim()) return 'noNamespace';
  return undefined;
}

export type ClusterSecretInfrastructure = {
  id: string;
  name: string;
  namespace: string;
  /** `trusted: false` : cluster écrit par l'organisation — admis pour cette source, rien de la plateforme n'y part. */
  trusted: boolean;
};

export type ClusterSecretCatalog = {
  selectable: ClusterSecretInfrastructure[];
  refused: { id: string; name: string; reason: ClusterSecretRefusal }[];
};

/** Les infrastructures proposées pour une identité `cluster-secret`, et les écartées avec leur raison. */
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

/** Le kvno n'a de sens que pour une keytab : des jetons de délégation n'en ont pas. */
export const declaresKvno = (values: FormValues) => values['content'] !== 'delegation-token';

/** La clé i18n d'une source (`cluster-secret` → `clusterSecret`). */
export const sourceKey = (source: IdentitySource | undefined) =>
  source === 'cluster-secret' ? 'clusterSecret' : (source ?? 'keytab');

export type ExpiryState = 'none' | 'ok' | 'soon' | 'expired';

/** Expirée, expire bientôt (< 14 j), à venir, ou non déclarée ; une date illisible se lit « non déclarée ». */
export function expiryState(expiresAt: string | undefined, now: Date): ExpiryState {
  if (!expiresAt) return 'none';
  const at = Date.parse(expiresAt);
  if (Number.isNaN(at)) return 'none';
  if (at <= now.getTime()) return 'expired';
  if (at - now.getTime() < EXPIRY_WARNING_DAYS * DAY) return 'soon';
  return 'ok';
}

/** Le principal d'une identité gérée : celui du projet dans le KDC géré (`run/<projectId>@<realm>`). */
export const managedPrincipal = (projectId: string, realm: string) => `run/${projectId}@${realm}`;

/** Le realm d'un principal (`svc@AD.EXEMPLE.FR` → `AD.EXEMPLE.FR`). */
export const realmOfPrincipal = (principal: string | undefined) => {
  const at = (principal ?? '').lastIndexOf('@');
  return at < 0 ? '' : (principal ?? '').slice(at + 1);
};

/** Les secrets PROPOSÉS pour une source : ceux du projet, étiquetés `<label>=true`. */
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

/** Les realms qu'une identité peut désigner : les déclarés (jamais la projection du KDC géré). */
export const declaredRealms = (realms: readonly KerberosRealm[] | undefined): FieldOption[] =>
  (realms ?? [])
    .filter((realm) => !realm.managed && realm.id)
    .map((realm) => ({ value: realm.id ?? '', label: realm.name ?? realm.id ?? '' }));

/** `2027-06-30` → `2027-06-30T00:00:00Z` ; vide ou illisible → `undefined`. */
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

/** Les refus du formulaire d'une source, chacun sous son champ (`kerberosK2.identities.form.problems.<key>`). */
export function identityIssues(
  source: IdentitySource,
  values: FormValues,
  context: {
    realms: readonly KerberosRealm[];
    secrets: readonly FieldOption[];
    managedRealm?: string | undefined;
    /** `cluster-secret` : les infrastructures PROPOSÉES (`clusterSecretCatalog`) ; absent, non contrôlé ici. */
    infrastructures?: readonly FieldOption[] | undefined;
  },
): IdentityIssue[] {
  const issues: IdentityIssue[] = [];
  const name = text(values['name']);
  if (name === '') issues.push({ path: 'name', key: 'required' });
  else if (!IDENTITY_NAME.test(name)) issues.push({ path: 'name', key: 'name' });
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

/** Les champs de la source, de la forme du contrat ; un champ vide n'est pas émis. */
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
    // Toujours émis (le serveur range `keytab` par défaut) : une relecture ne retire pas `/content` en silence.
    out.content = (IDENTITY_CONTENTS.find((known) => known === values['content']) ??
      'keytab') as IdentityContent;
    // Le kvno est DÉCLARÉ (graal ne lit jamais la keytab), et seulement pour une keytab.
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
 * Définition : l'objet COMPLET (`toJsonPatch` compare à l'original). La source ne change pas ; le kvno d'une keytab
 * est OBSERVÉ (lecture seule), celui d'un Secret du cluster déclaré.
 */
export function toIdentityEdit(identity: KerberosIdentity, values: FormValues): KerberosIdentity {
  const source = identity.source ?? 'keytab';
  // Une identité gérée : son principal et son realm sont ceux du KDC géré, posés par le serveur.
  if (source === 'managed') return { ...identity, name: text(values['name']) };
  const next: Record<string, unknown> = { ...identity, name: text(values['name']) };
  for (const key of EDITABLE) delete next[key];
  if (source === 'cluster-secret') delete next['kvno'];
  return { ...next, ...sourceFields(source, values) } as KerberosIdentity;
}
