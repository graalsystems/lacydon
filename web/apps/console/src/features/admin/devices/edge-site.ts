// SPDX-License-Identifier: Apache-2.0
import { ENROLLMENT_CODE_TTL_MS, type ContractDevice, type ContractEnrollment } from './device-api';

/**
 * Logique pure de « Ajouter un site edge » (ADR 0085, « Le parcours ») : rien ici ne touche au
 * réseau ni au DOM, tout est testé par `edge-site.test.ts`.
 */

/** Ce que l'écran garde, EN MÉMOIRE seulement, entre la création du code et l'arrivée du site. */
export type IssuedEdgeSite = {
  enrollmentId: string | undefined;
  name: string;
  /** Horodatage SERVEUR de l'enrôlement : un device créé après lui est candidat. */
  since: string | undefined;
  code: string | undefined;
  installCommand: string | undefined;
  /** Échéance du code, comptée depuis la réception de la réponse (24 h, protocole v1 §7). */
  expiresAt: Date;
};

export function issuedSite(enrollment: ContractEnrollment, name: string, receivedAt: Date): IssuedEdgeSite {
  return {
    enrollmentId: enrollment.id,
    name,
    since: enrollment.created,
    code: enrollment.code,
    installCommand: enrollment.install_command,
    expiresAt: new Date(receivedAt.getTime() + ENROLLMENT_CODE_TTL_MS),
  };
}

/**
 * Le site qui vient d'arriver : un device EN LIGNE, créé après l'enrôlement (deux horodatages du
 * même serveur, sans dérive d'horloge), et absent de la première liste vue (`known`) — garde pour un
 * enrôlement sans `created`. Le plus ancien gagne : c'est le premier boîtier qui a consommé un code.
 */
export function arrivedDevice(
  devices: readonly ContractDevice[],
  since: string | undefined,
  known: ReadonlySet<string> | undefined,
): ContractDevice | undefined {
  const threshold = since ? Date.parse(since) : Number.NaN;
  return devices
    .filter((device) => device.id && device.online === true)
    .filter((device) => !known?.has(device.id ?? ''))
    .filter((device) => {
      if (Number.isNaN(threshold)) return known !== undefined;
      const created = device.created ? Date.parse(device.created) : Number.NaN;
      return !Number.isNaN(created) && created >= threshold;
    })
    .sort((a, b) => (a.created ?? '').localeCompare(b.created ?? ''))[0];
}

/**
 * L'hôte à ouvrir en sortie : celui de l'URL que la commande télécharge (`curl -fsSL https://<api>/…`),
 * sinon celui de la console (même origine que l'API, ADR 0006).
 */
export function installHost(command: string | undefined, fallbackOrigin: string): string {
  const url = command?.match(/https?:\/\/[^\s/'"]+/u)?.[0];
  try {
    return new URL(url ?? fallbackOrigin).host;
  } catch {
    return fallbackOrigin;
  }
}
