// SPDX-License-Identifier: Apache-2.0
import { http, HttpResponse } from 'msw';
import type {
  ConnectionEgressFlow,
  EgressDestination,
  EgressJobUse,
} from '@/features/admin/firewall/firewall-api';
import { runtimeEnv } from '@/lib/env';
import { db } from './db';
import { connectionDb, type MockConnection } from './l07-db';

/**
 * `GET /connections/egress-flows` (2026-11-06) : calculé depuis les connexions du mock (`l07-db.ts`) et les jobs
 * (`db.ts`, liaisons de `job_4b91` et `job_9c13`), avec les règles de `RunConnections#of` du backend réduites à
 * ce que la graine contient :
 *   - `http` : son nom exact en 443 (https seulement, jamais une adresse IP), ou le namespace d'un service
 *     du cluster ;
 *   - une base, `sftp`, `hdfs` : `hôte:port` (le port RPC aussi pour hdfs), ou `namespace:port` dans le cluster ;
 *   - `s3` : aucune destination propre.
 * Un job ne nomme que les connexions de SON projet. Le mock ne simule pas de droits par projet : le membre
 * des e2e lit tous les projets.
 */
const route = (path: string) => `${runtimeEnv().apiUrl.replace(/\/+$/u, '')}${path}`;
const MEDIA = { 'Content-Type': 'application/vnd.graal.systems.v1.connection+json' };

const CLUSTER = /^([a-z0-9]([a-z0-9-]*[a-z0-9])?)\.([a-z0-9]([a-z0-9-]*[a-z0-9])?)\.svc(\.cluster\.local)?$/u;
const FQDN = /^([a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?\.)+[a-z]{2,63}$/u;

const DEFAULT_PORTS: Record<string, number> = {
  postgresql: 5432,
  mysql: 3306,
  mariadb: 3306,
  sftp: 22,
  hdfs: 9870,
};

function hostPort(host: string, port: number): EgressDestination {
  const cluster = CLUSTER.exec(host);
  return cluster ? { kind: 'cluster', namespace: cluster[3] ?? '', port } : { kind: 'host', host, port };
}

/** Les destinations d'une connexion, ou le refus que rendrait le lancement. */
export function egressOf(connection: MockConnection): {
  destinations: EgressDestination[];
  refused?: string;
} {
  if (connection.type === 'http') {
    let url: URL;
    try {
      url = new URL(connection.base_url ?? '');
    } catch {
      return {
        destinations: [],
        refused: `Connection ${connection.name} cannot open a run egress: its base_url is not a URL`,
      };
    }
    const host = url.hostname.toLowerCase();
    if (CLUSTER.test(host))
      return { destinations: [hostPort(host, Number(url.port || (url.protocol === 'http:' ? 80 : 443)))] };
    if (url.protocol !== 'https:' || (url.port && url.port !== '443'))
      return {
        destinations: [],
        refused: `Connection ${connection.name} cannot open a run egress: a run opens https on 443/TCP only`,
      };
    if (!FQDN.test(host))
      return {
        destinations: [],
        refused: `Connection ${connection.name} cannot open a run egress: its host is not an exact domain name (no IP address, no wildcard)`,
      };
    return { destinations: [{ kind: 'fqdn', host, port: 443 }] };
  }
  if (connection.type === 's3' || !connection.host) return { destinations: [] };
  const host = connection.host.trim().toLowerCase();
  const destinations = [hostPort(host, connection.port ?? DEFAULT_PORTS[connection.type] ?? 0)];
  if (connection.type === 'hdfs') destinations.push(hostPort(host, connection.rpc_port ?? 8020));
  return { destinations };
}

type JobOptions = {
  connections?: unknown;
  connection_bindings?: { connection_id?: unknown; role?: unknown }[];
};

function usesOf(connection: MockConnection): EgressJobUse[] {
  return db
    .jobs(connection.project_id)
    .map((job): EgressJobUse | undefined => {
      const options = (job.options ?? {}) as JobOptions;
      const cited = Array.isArray(options.connections) && options.connections.includes(connection.id);
      const roles = [
        ...new Set(
          (options.connection_bindings ?? [])
            .filter((binding) => binding.connection_id === connection.id && typeof binding.role === 'string')
            .map((binding) => String(binding.role)),
        ),
      ];
      if (!cited && roles.length === 0) return undefined;
      return {
        ...(job.id ? { job_id: job.id } : {}),
        ...(job.name ? { job_name: job.name } : {}),
        ...(cited ? { cited: true } : {}),
        ...(roles.length > 0 ? { bindings: roles } : {}),
      };
    })
    .filter((use): use is EgressJobUse => use !== undefined)
    .sort((a, b) =>
      String(a.job_name ?? '').localeCompare(String(b.job_name ?? ''), 'fr', { sensitivity: 'base' }),
    );
}

export function egressFlows(): ConnectionEgressFlow[] {
  const projectName = (id: string) => db.project(id)?.name ?? id;
  return [...connectionDb.all()]
    .sort(
      (a, b) =>
        projectName(a.project_id).localeCompare(projectName(b.project_id), 'fr', { sensitivity: 'base' }) ||
        a.name.localeCompare(b.name, 'fr', { sensitivity: 'base' }) ||
        a.id.localeCompare(b.id),
    )
    .map((connection) => {
      const { destinations, refused } = egressOf(connection);
      const jobs = usesOf(connection);
      return {
        connection_id: connection.id,
        connection_name: connection.name,
        connection_type: connection.type,
        project_id: connection.project_id,
        ...(connection.managed ? { managed: true } : {}),
        ...(destinations.length > 0 ? { destinations } : {}),
        ...(jobs.length > 0 ? { jobs } : {}),
        ...(refused ? { refused } : {}),
      };
    });
}

export function egressHandlers() {
  return [
    http.get(route('/connections/egress-flows'), () => HttpResponse.json(egressFlows(), { headers: MEDIA })),
  ];
}
