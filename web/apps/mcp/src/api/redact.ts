// SPDX-License-Identifier: Apache-2.0
/**
 * Filet de sécurité appliqué à **toute** sortie d'outil, succès comme erreur (`src/server.ts`) :
 * aucune valeur de secret, aucun jeton, aucune clé S3 ne part vers le modèle de langage.
 *
 * Les outils projettent déjà leurs sorties (`list_secrets` ne rend que des noms, un entrepôt de
 * données perd son mot de passe) ; ce filet couvre ce qu'une projection oublierait ou ce qu'un
 * backend ajouterait demain. Les noms viennent du contrat (`merged.yaml`, propriétés des schémas
 * `S3Uri`, `KubernetesTarget`, `DataWarehouse`, `User`, `Identity`, `Secret`…).
 *
 * `key` n'en fait **pas** partie : c'est la clé d'une librairie (`code_key`), d'un quota ou d'une
 * métrique, que les agents doivent pouvoir lire.
 */
const SECRET_KEYS = new Set([
  'password',
  'passwd',
  'secret',
  'client_secret',
  'secret_key',
  'secret_access_key',
  'access_key',
  'access_key_id',
  'access_secret',
  'remote_application_secret',
  'service_account_credentials',
  'credentials',
  'credential',
  'bind_credential',
  'kubeconfig',
  'device_certificate',
  'private_key',
  'private_key_pem',
  // Un kubeconfig déplié (`client-key-data`, normalisé en `client_key_data`).
  'client_key_data',
  // ADR 0085 : la commande d'installation d'un device edge porte son code d'enrôlement.
  'install_command',
  'enrollment_code',
  'connection_string',
  'sas_token',
  'session_token',
  'token',
  'access_token',
  'refresh_token',
  'id_token',
  'api_key',
  'apikey',
  'authorization',
  'docker_config_json',
  // ADR 0114 (KG2e, revue sécurité du 2026-11-09) : une keytab Kerberos, l'identifiant du secret scellé de la clé racine
  // d'un KDC géré. graal-api ne les rend à aucun outil aujourd'hui ; le filet les couvre si un corps les portait demain.
  'keytab',
  'root_secret_id',
]);

/**
 * Suffixes qui trahissent un secret quel que soit le préfixe (`registry_password`, `bot_token`,
 * `bind_credential` — le mot de passe de liaison d'un annuaire LDAP, `bindCredential` chez Keycloak…).
 */
const SECRET_SUFFIX = /(_password|_secret|_token|_secret_key|_access_key|_credentials?)$/i;

export const REDACTED = '[redacted]';

export function isSecretKey(key: string): boolean {
  const normalized = key
    .replace(/([a-z])([A-Z])/g, '$1_$2')
    .replace(/-/g, '_')
    .toLowerCase();
  return SECRET_KEYS.has(normalized) || SECRET_SUFFIX.test(normalized);
}

/**
 * Un code d'enrôlement edge (ADR 0085 §7) : `XXXX-XXXX`, alphabet `[A-Z2-9]` sans `I` ni `O`, à
 * usage unique, valable 24 h — il suffit à enrôler un boîtier dans le locataire.
 *
 * `code` ne peut PAS entrer dans `SECRET_KEYS` : c'est aussi le code de toute erreur du contrat
 * (`DEVICE_NOT_FOUND`, `feature_disabled`…), que l'agent doit lire. Le filet masque donc `code`
 * par sa VALEUR : seule une valeur de cette forme exacte est retirée.
 */
const ENROLLMENT_CODE = /^[A-HJ-NP-Z2-9]{4}-[A-HJ-NP-Z2-9]{4}$/u;

function isEnrollmentCode(key: string, value: unknown): boolean {
  return key.toLowerCase() === 'code' && typeof value === 'string' && ENROLLMENT_CODE.test(value);
}

/**
 * L'UNIQUE exception au filet (lot orchestration, 2026-10-10) : le secret HMAC d'un déclencheur
 * webhook, que le backend ne rend qu'à la création (et à la rotation, que le catalogue n'expose pas).
 * Masqué, il serait perdu : l'agent ne pourrait jamais signer un appel, et le seul recours serait
 * une rotation dans la console.
 *
 * Trois verrous, testés (`test/tools-more.test.ts`, « déclencheurs ») :
 * 1. la valeur n'est révélée que si elle est enveloppée dans un `RevealedSecret` — une instance de
 *    classe, que **seul le code d'un outil** peut construire : un corps JSON du backend n'en contient
 *    jamais, donc rien de ce que l'API ajouterait demain ne passe par là ;
 * 2. l'enveloppe n'est honorée que pour un outil déclaré `revealsSecret: true` (`src/server.ts`) ;
 *    partout ailleurs elle est masquée comme n'importe quel secret. `test/contract.test.ts` exige
 *    que `create_trigger` soit le seul outil à le déclarer ;
 * 3. le reste de la sortie de cet outil reste filtré : le `secret` du déclencheur lui-même, tel que
 *    l'API le rend, est masqué ; seule la copie enveloppée sort, une fois.
 */
export class RevealedSecret {
  readonly value: string;
  readonly reason: string;
  constructor(value: string, reason: string) {
    this.value = value;
    this.reason = reason;
  }
}

export type RedactOptions = {
  /** Honorer les `RevealedSecret` (outil `revealsSecret` seulement). Défaut : non. */
  allowReveal?: boolean;
};

/**
 * Une clé privée PEM, quel que soit le nom de son champ (revue sécurité du 2026-11-09, KG2e) : masquée par sa VALEUR.
 * Un certificat ou une clé PUBLIQUE (l'ancre PKINIT `ca_pem`) ne l'est pas.
 */
const PRIVATE_KEY_PEM = /-----BEGIN [A-Z0-9 ]*PRIVATE KEY-----/u;

/**
 * Copie profonde où toute valeur rangée sous un nom de secret est remplacée par `[redacted]`, ainsi que toute chaîne
 * qui porte une clé privée PEM.
 */
export function redactSecrets(value: unknown, depth = 0, options: RedactOptions = {}): unknown {
  if (value instanceof RevealedSecret) return options.allowReveal ? value.value : REDACTED;
  if (typeof value === 'string' && PRIVATE_KEY_PEM.test(value)) return REDACTED;
  if (depth > 32 || value === null || typeof value !== 'object') return value;
  if (Array.isArray(value)) return value.map((item) => redactSecrets(item, depth + 1, options));
  const out: Record<string, unknown> = {};
  for (const [key, inner] of Object.entries(value as Record<string, unknown>)) {
    out[key] =
      (isSecretKey(key) || isEnrollmentCode(key, inner)) &&
      inner !== null &&
      inner !== undefined &&
      inner !== '' &&
      !(options.allowReveal && inner instanceof RevealedSecret)
        ? REDACTED
        : redactSecrets(inner, depth + 1, options);
  }
  return out;
}
