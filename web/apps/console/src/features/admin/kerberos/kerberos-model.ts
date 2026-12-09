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
 * Logique pure de l'écran Kerberos (ADR 0114, KG2e), testée par `kerberos-model.test.ts`. Les motifs sont ceux du
 * serveur (`ManagedKdcManager`, `KerberosUserSso`) : refus avant l'aller-retour, le serveur reste le juge.
 */

/** `ManagedKdcRequest.realm` : `^[A-Z0-9][A-Z0-9.-]{0,62}$`. */
export const REALM = /^[A-Z0-9][A-Z0-9.-]{0,62}$/u;

/** Le realm par défaut du serveur : l'identifiant du locataire en majuscules, suffixe `.GRAAL`. */
export const defaultRealm = (tenant: string) => `${tenant.toUpperCase()}.GRAAL`;

/** `KerberosPrincipalRequest.name` : `<service>/<hôte>`, sans realm ; `HTTP` est le seul service en majuscules. */
export const SERVICE_PRINCIPAL = /^(HTTP|[a-z][a-z0-9-]{0,30})\/[a-z0-9][a-z0-9.-]{0,200}$/u;
/** Réservés par le serveur (400 `KERBEROS_KDC_INVALID`). */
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
 * Où un KDC peut vivre : la règle de lieu des entrepôts gérés (ADR 0114 §1, ADR 0100) — infrastructure Kubernetes
 * FIABLE, PRIVÉE au locataire, à namespace propre. Le namespace des runs, que la console ne connaît pas, est refusé
 * par le serveur (400 `INFRASTRUCTURE_WORKLOAD_UNSUPPORTED`).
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

/** Un état inconnu du contrat se lit `unknown` (et s'affiche tel quel). */
export const kdcState = (state: string | undefined): KdcState =>
  KDC_STATES.find((known) => known === state) ?? 'unknown';

export const KDC_STATE_TONE: Record<KdcState, 'success' | 'secondary' | 'info' | 'destructive'> = {
  running: 'success',
  starting: 'info',
  stopped: 'secondary',
  failed: 'destructive',
  unknown: 'secondary',
};

/** Ce qu'un administrateur peut faire d'un principal, par sorte (ADR 0114 §1, addendum KG2 ; rétablir : KG2c) : */
export const principalActions = (kind: PrincipalKind | undefined, retired = false) => ({
  // la keytab d'un run ne se télécharge jamais, celle d'un utilisateur n'existe pas (PKINIT, `-nokey`) ;
  keytab: kind === 'service',
  // un run change de kvno avec son projet, un utilisateur n'a pas de clé ;
  rotate: kind === 'service',
  // un service est retiré ; un utilisateur est RÉVOQUÉ (son nom reste figé à son `sub`) ; un run vit avec son projet.
  remove: kind === 'service',
  revoke: kind === 'user' && !retired,
  // un membre révoqué se RÉTABLIT (même principal, même nom).
  restore: kind === 'user' && retired,
});

/** Ordre d'affichage : les utilisateurs, puis les services, puis les runs ; par nom dans chaque sorte. */
const KIND_ORDER: Record<PrincipalKind, number> = { user: 0, service: 1, run: 2 };
/** Ordre : membres actifs, membres révoqués, services, runs ; par nom dans chaque groupe. */
export const principalSortValue = (principal: KerberosPrincipal) =>
  `${principal.kind ? KIND_ORDER[principal.kind] : 9}${principal.retired ? 1 : 0}:${principal.name ?? ''}`;

/** Le membre auquel un principal d'utilisateur est figé (`user_subject` = `remote_user_id`), s'il est connu. */
export const memberOfSubject = (members: ContractMember[] | undefined, subject: string | undefined) =>
  subject ? (members ?? []).find((member) => member.remote_user_id === subject) : undefined;

/** Les commandes du poste pour CE locataire (`web/apps/cli`, KG2d) : se connecter, puis obtenir le ticket. */
export function cliCommands(origin: string, tenant: string): string {
  return [`graal login --url ${origin} --tenant ${tenant}`, 'eval "$(graal kinit)"', 'klist'].join('\n');
}

/** Nom de fichier de l'autorité PKINIT d'un realm (`~/.config/graal/kerberos/<REALM>/ca.pem` pour la CLI). */
export const caFileName = (realm: string | undefined) => `${(realm ?? 'kerberos').toLowerCase()}-ca.pem`;
export const krb5FileName = (realm: string | undefined) => `${(realm ?? 'kerberos').toLowerCase()}-krb5.conf`;

/** Le texte d'un échec : le refus nommé du KDC traduit, sinon le 501, sinon celui des patterns. */
export function kerberosFailure(t: TFunction, error: unknown): string {
  if (error instanceof ApiError && isKerberosCode(error.code)) return t(`kerberos.codes.${error.code}`);
  if (error instanceof ApiError && error.status === 501) return t('kerberos.codes.feature_disabled');
  return problemDescription(t, classifyError(error), error);
}

/** Le KDC n'existe pas : 404 `KERBEROS_KDC_NOT_FOUND` (l'écran propose alors de le créer). */
export const isKdcMissing = (error: unknown) =>
  error instanceof ApiError && error.status === 404 && error.code === 'KERBEROS_KDC_NOT_FOUND';

/** Pourquoi la carte d'un membre n'a rien à montrer : chaque refus prévu de `me/client-config` a son texte. */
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
