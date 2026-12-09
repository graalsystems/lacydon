// SPDX-License-Identifier: Apache-2.0
import { apiFetch } from '@graal/api';
import { queryOptions } from '@tanstack/react-query';

/**
 * Le KDC Kerberos GÉRÉ du locataire (ADR 0114, lots KG1, KG2b ; écran KG2e) — tag `kerberos` de `merged.yaml`.
 * Appels typés locaux sur le contrat, comme le reste de la console (le client orval régénéré est gitignoré et
 * n'est pas exporté par `@graal/api`).
 *
 * Tout est en `application/json` (aucune `resource`, aucun prédicat `accept` côté routeur). Les routes de
 * l'administrateur (`/kerberos/kdc`, `/kerberos/kdc/principals…`) exigent `/tenant/admin` ; `me/client-config` est
 * celle de l'utilisateur HUMAIN du realm du locataire (jeton de la console ou de `graal-cli`), 403 pour un
 * administrateur de la plateforme ou un jeton machine.
 *
 * La console n'appelle JAMAIS `POST /kerberos/kdc/me/certificate` : un certificat PKINIT se demande depuis le poste
 * (`graal kinit`, `web/apps/cli`), qui garde sa clé privée. Aucune clé, aucun certificat d'utilisateur ne passe ici.
 */
export const KDC_STATES = ['stopped', 'starting', 'running', 'failed', 'unknown'] as const;
export type KdcState = (typeof KDC_STATES)[number];

/** Schéma `ManagedKdc` : jamais l'identifiant du secret scellé de la clé racine. */
export type ManagedKdc = {
  id?: string;
  realm?: string;
  infrastructure_id?: string;
  state?: KdcState;
  /** `<nom>.<namespace>.svc.cluster.local` */
  host?: string;
  port?: number;
  /** Absent = faux. */
  sso_users?: boolean;
  created?: string;
};

/** Schéma `ManagedKdcRequest`. */
export type ManagedKdcRequest = { infrastructure_id: string; realm?: string };

export const PRINCIPAL_KINDS = ['run', 'service', 'user'] as const;
export type PrincipalKind = (typeof PRINCIPAL_KINDS)[number];

/**
 * Schéma `KerberosPrincipal`. Un principal d'utilisateur révoqué n'est listé qu'avec `include_retired=true`
 * (`retired: true`) ; `POST …/restore` le remet dans le KDC (KG2c).
 */
export type KerberosPrincipal = {
  id?: string;
  /** Sans realm. */
  name?: string;
  /** `name@REALM`. */
  principal?: string;
  kind?: PrincipalKind;
  kvno?: number;
  project_id?: string;
  /** `kind: user` : le `sub` Keycloak auquel le principal est figé. */
  user_subject?: string;
  /** `kind: user`, avec `include_retired=true` seulement : RÉVOQUÉ (hors du KDC, son nom gardé). */
  retired?: boolean;
  created?: string;
};

/** Schéma `KerberosClientConfig` : rien de secret (l'autorité PKINIT est l'ancre PUBLIQUE de tout poste). */
export type KerberosClientConfig = {
  realm?: string;
  /** `host:88`, à l'intérieur du cluster. */
  kdc?: string;
  /** Le relais HTTPS (MS-KKDCP) ; absent tant que le lot KG2c n'existe pas. */
  proxy_url?: string;
  ca_pem?: string;
  /** Rendu par graal ; `@GRAAL_PKINIT_ANCHORS@` est à remplacer par le chemin absolu de `ca_pem`. */
  krb5_conf?: string;
  /** `nom@REALM` de l'appelant. */
  principal?: string;
};

/** Le marqueur que le poste remplace par le chemin absolu de l'autorité (`KerberosUserSso.krb5Conf`). */
export const PKINIT_ANCHORS_MARKER = '@GRAAL_PKINIT_ANCHORS@';

/**
 * Les refus nommés du KDC géré (`StandardErrorCodes`, backend) : chacun a son texte traduit
 * (`kerberos.codes.*`). `KERBEROS_USER_LIMIT` et `KERBEROS_USER_REVOKED` viennent de la délivrance d'un
 * certificat (la CLI) ; ils sont traduits ici pour le jour où la console rétablit un utilisateur.
 */
export const KERBEROS_CODES = [
  'KERBEROS_KDC_NOT_FOUND',
  'KERBEROS_KDC_INVALID',
  'KERBEROS_KDC_ALREADY_EXISTS',
  'KERBEROS_KDC_NOT_READY',
  'KERBEROS_PRINCIPAL_NOT_FOUND',
  'KERBEROS_SSO_USERS_DISABLED',
  'KERBEROS_USER_NAME_INVALID',
  'KERBEROS_USER_NAME_TAKEN',
  'KERBEROS_USER_REVOKED',
  'KERBEROS_USER_LIMIT',
] as const;
export type KerberosCode = (typeof KERBEROS_CODES)[number];

export const isKerberosCode = (code: unknown): code is KerberosCode =>
  KERBEROS_CODES.some((known) => known === code);

const JSON_BODY = { 'Content-Type': 'application/json' };

export const getManagedKdc = (signal?: AbortSignal) =>
  apiFetch<ManagedKdc>({ url: '/kerberos/kdc', method: 'GET', signal });
export const createManagedKdc = (request: ManagedKdcRequest) =>
  apiFetch<ManagedKdc>({ url: '/kerberos/kdc', method: 'POST', data: request });
export const deleteManagedKdc = () => apiFetch<void>({ url: '/kerberos/kdc', method: 'DELETE' });
/**
 * `PATCH /kerberos/kdc` : `ManagedKdcUpdate` (`sso_users` SEUL) en `application/json`. Écart écrit à la règle des
 * éditions en JSON Patch (`web/CLAUDE.md`, convention 5) : le contrat ne déclare que ce corps-là, et le mutator poserait
 * sinon `application/json-patch+json` sur un `PATCH`.
 */
export const updateSsoUsers = (ssoUsers: boolean) =>
  apiFetch<ManagedKdc>({
    url: '/kerberos/kdc',
    method: 'PATCH',
    data: { sso_users: ssoUsers },
    headers: JSON_BODY,
  });

/** Les révoqués compris (`include_retired=true`) : l'écran les montre pour pouvoir les rétablir. */
export const listKdcPrincipals = (signal?: AbortSignal) =>
  apiFetch<KerberosPrincipal[]>({
    url: '/kerberos/kdc/principals',
    method: 'GET',
    params: { include_retired: true },
    signal,
  });
export const createServicePrincipal = (name: string) =>
  apiFetch<KerberosPrincipal>({ url: '/kerberos/kdc/principals', method: 'POST', data: { name } });
/** Un principal de service est retiré ; un principal d'UTILISATEUR est RÉVOQUÉ (son nom reste le sien). */
export const deleteKdcPrincipal = (id: string) =>
  apiFetch<void>({ url: `/kerberos/kdc/principals/${encodeURIComponent(id)}`, method: 'DELETE' });
/** Remet un membre RÉVOQUÉ dans le KDC (KG2c), sous le plafond de 500 membres (409 `KERBEROS_USER_LIMIT`). */
export const restoreKdcPrincipal = (id: string) =>
  apiFetch<KerberosPrincipal>({
    url: `/kerberos/kdc/principals/${encodeURIComponent(id)}/restore`,
    method: 'POST',
  });
export const rotateKdcPrincipal = (id: string) =>
  apiFetch<KerberosPrincipal>({
    url: `/kerberos/kdc/principals/${encodeURIComponent(id)}/rotate`,
    method: 'POST',
  });
/** La keytab d'un principal de SERVICE (celle d'un run ne se télécharge jamais : 400 `KERBEROS_KDC_INVALID`). */
export const downloadKeytab = (id: string) =>
  apiFetch<Blob>({
    url: `/kerberos/kdc/principals/${encodeURIComponent(id)}/keytab`,
    method: 'GET',
    responseType: 'blob',
    headers: { Accept: 'application/octet-stream' },
  });

/** Lecture seule, sans effet : le principal rendu est celui que l'appelant AURA à son premier `graal kinit`. */
export const getKerberosClientConfig = (signal?: AbortSignal) =>
  apiFetch<KerberosClientConfig>({ url: '/kerberos/kdc/me/client-config', method: 'GET', signal });

export const kerberosKeys = {
  kdc: (tenant: string) => [tenant, 'kerberos', 'kdc'] as const,
  principals: (tenant: string) => [tenant, 'kerberos', 'principals'] as const,
  clientConfig: (tenant: string) => [tenant, 'kerberos', 'client-config'] as const,
};

/** Relu toutes les 3 s tant que le KDC démarre (même rythme que les entrepôts gérés). */
export const managedKdcQuery = (tenant: string) =>
  queryOptions({
    queryKey: kerberosKeys.kdc(tenant),
    queryFn: ({ signal }) => getManagedKdc(signal),
    retry: false,
    refetchInterval: (query) => (query.state.data?.state === 'starting' ? 3_000 : false),
  });

export const kdcPrincipalsQuery = (tenant: string) =>
  queryOptions({
    queryKey: kerberosKeys.principals(tenant),
    queryFn: ({ signal }) => listKdcPrincipals(signal),
    retry: false,
  });

export const kerberosClientConfigQuery = (tenant: string) =>
  queryOptions({
    queryKey: kerberosKeys.clientConfig(tenant),
    queryFn: ({ signal }) => getKerberosClientConfig(signal),
    retry: false,
    // `Cache-Control: no-store` côté serveur ; côté console, gardée le temps de l'onglet seulement.
    gcTime: 0,
  });
