// SPDX-License-Identifier: Apache-2.0
import type { ConnectionEgressFlow, EgressDestination } from './firewall-api';

/**
 * Pure rules of the "Outbound flows allowed by connections" section (2026-11-06), tested by
 * `egress-model.test.ts`. No translated text: the screen sets the labels.
 */

/** `host:port`, `namespace:port` (cluster service), `name:443` (FQDN), `name:port → address` (pinned). */
export function destinationText(destination: EgressDestination): string {
  const port = destination.port === undefined ? '' : `:${destination.port}`;
  if (destination.kind === 'cluster') return `${destination.namespace ?? '?'}${port}`;
  if (destination.kind === 'pinned')
    return `${destination.host ?? '?'}${port}${destination.address ? ` → ${destination.address}` : ''}`;
  return `${destination.host ?? '?'}${port}`;
}

/** What the search field looks for: connection, type, destinations, jobs. */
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
