// SPDX-License-Identifier: Apache-2.0
import type { ConnectionEgressFlow, EgressDestination } from './firewall-api';

/**
 * Règles pures de la section « Flux sortants autorisés par les connexions » (2026-11-06), testées par
 * `egress-model.test.ts`. Aucun texte traduit : l'écran pose les libellés.
 */

/** `hôte:port`, `namespace:port` (service du cluster), `nom:443` (FQDN), `nom:port → adresse` (épinglé). */
export function destinationText(destination: EgressDestination): string {
  const port = destination.port === undefined ? '' : `:${destination.port}`;
  if (destination.kind === 'cluster') return `${destination.namespace ?? '?'}${port}`;
  if (destination.kind === 'pinned')
    return `${destination.host ?? '?'}${port}${destination.address ? ` → ${destination.address}` : ''}`;
  return `${destination.host ?? '?'}${port}`;
}

/** Ce que cherche le champ de recherche : connexion, type, destinations, jobs. */
export function egressSearchText(flow: ConnectionEgressFlow): string {
  return [
    flow.connection_name,
    flow.connection_type,
    ...(flow.destinations ?? []).map(destinationText),
    ...(flow.jobs ?? []).map((use) => use.job_name),
  ]
    .filter(Boolean)
    .join(' ');
}
