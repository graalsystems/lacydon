// SPDX-License-Identifier: Apache-2.0
import { beforeEach, describe, expect, it } from 'vitest';
import { resetDb } from './db';
import { egressFlows, egressOf } from './egress-handlers';
import { resetL07Db, type MockConnection } from './l07-db';

/**
 * Le mock de `GET /connections/egress-flows` suit les règles de `RunConnections#of` du backend (lecture du code
 * du 2026-11-06) : ce que l'écran du pare-feu montre en dépend.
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

describe('flux sortants des connexions (mock)', () => {
  it('http : nom exact en 443 ; une IP ou du http clair est refusé, avec la raison du backend', () => {
    expect(egressOf(connection({ base_url: 'https://odre.opendatasoft.com' })).destinations).toEqual([
      { kind: 'fqdn', host: 'odre.opendatasoft.com', port: 443 },
    ]);
    expect(egressOf(connection({ base_url: 'https://203.0.113.7' })).refused).toContain('exact domain name');
    expect(egressOf(connection({ base_url: 'http://api.example.fr' })).refused).toContain('443/TCP only');
  });

  it('une base : hôte:port, ou namespace:port pour un service du cluster ; s3 : rien', () => {
    expect(
      egressOf(connection({ type: 'postgresql', host: 'dw-5f1c0a9e2b7d.graal-entrepots.svc', port: 5432 }))
        .destinations,
    ).toEqual([{ kind: 'cluster', namespace: 'graal-entrepots', port: 5432 }]);
    expect(egressOf(connection({ type: 's3', bucket_id: 'bkt' })).destinations).toEqual([]);
  });

  it('chaque connexion de la graine, avec les jobs qui la lient', () => {
    const flows = egressFlows();
    const odre = flows.find((flow) => flow.connection_id === 'cnx_api_odre');
    expect(odre?.destinations).toEqual([{ kind: 'fqdn', host: 'odre.opendatasoft.com', port: 443 }]);
    expect(odre?.jobs?.map((use) => use.job_id).sort()).toEqual(['job_4b91', 'job_dlt1']);
    expect(odre?.jobs?.find((use) => use.job_id === 'job_4b91')?.bindings).toEqual(['source']);
    // Le job dlt de la graine cite la connexion (egress) ET la lie.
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
