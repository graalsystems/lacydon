// SPDX-License-Identifier: Apache-2.0
import { ENROLLMENT_CODE_TTL_MS, type ContractDevice, type ContractEnrollment } from './device-api';

/**
 * Pure logic of "Add an edge site" (ADR 0085, "The journey"): nothing here touches the
 * network or the DOM, everything is tested by `edge-site.test.ts`.
 */

/** What the screen keeps, IN MEMORY only, between the creation of the code and the arrival of the site. */
export type IssuedEdgeSite = {
  enrollmentId: string | undefined;
  name: string;
  /** SERVER timestamp of the enrollment: a device created after it is a candidate. */
  since: string | undefined;
  code: string | undefined;
  installCommand: string | undefined;
  /** Expiry of the code, counted from the reception of the response (24 h, protocol v1 §7). */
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
 * The site that has just arrived: an ONLINE device, created after the enrollment (two timestamps of the
 * same server, without clock drift), and absent from the first list seen (`known`) — a guard for an
 * enrollment without `created`. The oldest wins: it is the first box that consumed a code.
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
 * The host to open for egress: that of the URL the command downloads (`curl -fsSL https://<api>/…`),
 * otherwise that of the console (same origin as the API, ADR 0006).
 */
export function installHost(command: string | undefined, fallbackOrigin: string): string {
  const url = command?.match(/https?:\/\/[^\s/'"]+/u)?.[0];
  try {
    return new URL(url ?? fallbackOrigin).host;
  } catch {
    return fallbackOrigin;
  }
}
