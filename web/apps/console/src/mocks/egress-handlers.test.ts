// SPDX-License-Identifier: Apache-2.0
import { beforeEach, describe, expect, it } from 'vitest';
import { resetDb } from './db';
import { egressFlows, egressOf } from './egress-handlers';
import { resetL07Db, type MockConnection } from './l07-db';

/**
 * The `GET /connections/egress-flows` mock follows the rules of the backend's `RunConnections#of` (reading
 * of the
 * code of 2026-11-06): what the firewall screen shows depends on it.
 */
const connection = (patch: Partial<MockConnection>): MockConnection => ({
  id: 'cnx_x',
  name: 'x',
  type: 'http',
  project_id: 'prj_conso',
  owner: 'Camille Martin',
  created: '2026-11-06T00:00:00Z',
  updated: '2026-11-06T00:00:00Z',
  ...patch,
});

beforeEach(() => {
  resetDb();
  resetL07Db();
});

describe('connection egress flows (mock)', () => {
  it('http: exact name on 443; an IP or plain http is refused, with the backend’s reason', () => {
    expect(egressOf(connection({ base_url: 'https://odre.opendatasoft.com' })).destinations).toEqual([
      { kind: 'fqdn', host: 'odre.opendatasoft.com', port: 443 },
    ]);
    expect(egressOf(connection({ base_url: 'https://203.0.113.7' })).refused).toContain('exact domain name');
    expect(egressOf(connection({ base_url: 'http://api.example.fr' })).refused).toContain('443/TCP only');
  });

  it('a database: host:port, or namespace:port for a cluster service; s3: nothing', () => {
    expect(
      egressOf(connection({ type: 'postgresql', host: 'dw-5f1c0a9e2b7d.graal-warehouses.svc', port: 5432 }))
        .destinations,
    ).toEqual([{ kind: 'cluster', namespace: 'graal-warehouses', port: 5432 }]);
    expect(egressOf(connection({ type: 's3', bucket_id: 'bkt' })).destinations).toEqual([]);
  });

  it('every seed connection, with the jobs that bind it', () => {
    const flows = egressFlows();
    const odre = flows.find((flow) => flow.connection_id === 'cnx_api_odre');
    expect(odre?.destinations).toEqual([{ kind: 'fqdn', host: 'odre.opendatasoft.com', port: 443 }]);
    expect(odre?.jobs?.map((use) => use.job_id).sort()).toEqual(['job_4b91', 'job_dlt1']);
    expect(odre?.jobs?.find((use) => use.job_id === 'job_4b91')?.bindings).toEqual(['source']);
    // The seed dlt job cites the connection (egress) AND binds it.
    expect(odre?.jobs?.find((use) => use.job_id === 'job_dlt1')).toMatchObject({
      cited: true,
      bindings: ['source'],
    });
    const referentiel = flows.find((flow) => flow.connection_id === 'cnx_pg_referentiel');
    expect(referentiel?.managed).toBe(true);
    expect(referentiel?.jobs?.find((use) => use.job_id === 'job_9c13')?.bindings).toEqual(['destination']);
    expect(referentiel?.jobs?.find((use) => use.job_id === 'job_dlt1')?.bindings).toEqual(['destination']);
    expect(flows.find((flow) => flow.connection_id === 'cnx_sftp_meteo')?.jobs).toBeUndefined();
  });
});
