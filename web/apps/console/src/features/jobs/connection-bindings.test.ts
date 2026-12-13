// SPDX-License-Identifier: Apache-2.0
import { describe, expect, it } from 'vitest';
import {
  bindingsOf,
  bindingVariable,
  bindingVariables,
  connectionBindingProblems,
  jobsBindingConnection,
  MAX_CONNECTION_BINDINGS,
} from './connection-bindings';

const CONNECTIONS = [
  { id: 'cnx_pg', type: 'postgresql', host: 'pg.internal' },
  { id: 'cnx_http', type: 'http', base_url: 'https://api.exemple.fr' },
  { id: 'cnx_s3', type: 's3', bucket_id: 'bkt_1' },
  { id: 'cnx_sftp', type: 'sftp', host: 'sftp.exemple.fr' },
  { id: 'cnx_eco', type: 'ecphoria', host: 'ds-x.ns.svc', data_store_id: 'ds_ecphoria_corpus' },
  { id: 'cnx_eco_vide', type: 'ecphoria', host: 'ds-x.ns.svc' },
  { id: 'cnx_qdrant', type: 'qdrant', host: 'ds-q.ns.svc', data_store_id: 'ds_q' },
  { id: 'cnx_vide', type: 'http' },
];
const problems = (
  bindings: { connection_id?: unknown; role?: unknown; prefix?: unknown }[],
  env?: Record<string, string>,
) =>
  connectionBindingProblems(bindings, { connections: CONNECTIONS, env }).map(({ index, problem, detail }) => [
    index,
    problem,
    detail,
  ]);

describe('connexions liées (ADR 0109) : les règles de ConnectionBindingRules', () => {
  it('le séparateur suit le préfixe : « _ », ou « __ » s’il en contient déjà (convention dlt)', () => {
    expect(bindingVariable('SOURCE_PG', 'HOST')).toBe('SOURCE_PG_HOST');
    expect(bindingVariable('DESTINATION__POSTGRES', 'CREDENTIALS')).toBe(
      'DESTINATION__POSTGRES__CREDENTIALS',
    );
  });

  it('les variables d’une base, d’un http et d’un s3 ; les secrètes et le fichier sont nommés', () => {
    const pg = bindingVariables('postgresql', 'PG');
    expect(pg.map((variable) => variable.name)).toEqual([
      'PG_TYPE',
      'PG_ROLE',
      'PG_HOST',
      'PG_PORT',
      'PG_DATABASE',
      'PG_SCHEMA',
      'PG_USER',
      'PG_SSLMODE',
      'PG_SSLROOTCERT',
      'PG_PASSWORD',
      'PG_URL',
      'PG_CREDENTIALS',
      'PG_JDBC_URL',
    ]);
    expect(pg.filter((variable) => variable.kind === 'secret').map((variable) => variable.name)).toEqual([
      'PG_PASSWORD',
      'PG_URL',
      'PG_CREDENTIALS',
    ]);
    expect(pg.find((variable) => variable.name === 'PG_SSLROOTCERT')?.kind).toBe('file');
    expect(bindingVariables('http', 'API').map((variable) => variable.name)).toContain('API_AUTH_HEADER');
    // <P>_URL = base_url, en clair : BOOND_API donne BOOND_API_URL (client360)
    const boond = bindingVariables('http', 'BOOND_API');
    expect(boond.find((variable) => variable.name === 'BOOND_API_URL')?.kind).toBe('plain');
    expect(boond.map((variable) => variable.name)).toContain('BOOND_API_BASE_URL');
    expect(new Set(boond.map((variable) => variable.name)).size).toBe(boond.length);
    expect(bindingVariables('s3', 'LAKE').find((v) => v.name === 'LAKE_SECRET_ACCESS_KEY')?.kind).toBe(
      'secret',
    );
    expect(bindingVariables('sftp', 'X')).toEqual([]);
  });

  it('une liaison valide ne lève rien', () => {
    expect(
      problems([
        { connection_id: 'cnx_pg', role: 'source', prefix: 'SOURCE_PG' },
        { connection_id: 'cnx_s3', role: 'destination', prefix: 'DESTINATION__S3' },
      ]),
    ).toEqual([]);
  });

  it('forme : connexion, rôle, motif du préfixe, réservé, doublon, prolongement', () => {
    expect(problems([{ connection_id: '', role: 'source', prefix: 'A' }])).toEqual([
      [0, 'connectionRequired', undefined],
    ]);
    expect(problems([{ connection_id: 'cnx_pg', role: 'lecture', prefix: 'A' }])).toEqual([
      [0, 'roleInvalid', undefined],
    ]);
    expect(problems([{ connection_id: 'cnx_pg', role: 'source', prefix: 'pg' }])).toEqual([
      [0, 'prefixInvalid', 'pg'],
    ]);
    expect(problems([{ connection_id: 'cnx_pg', role: 'source', prefix: 'AWS_PG' }])).toEqual([
      [0, 'prefixReserved', 'AWS_PG'],
    ]);
    // `GRAALX` ne prolonge pas `GRAAL` (pas de « _ ») : accepté, comme au serveur.
    expect(problems([{ connection_id: 'cnx_pg', role: 'source', prefix: 'GRAALX' }])).toEqual([]);
    expect(
      problems([
        { connection_id: 'cnx_pg', role: 'source', prefix: 'PG' },
        { connection_id: 'cnx_http', role: 'source', prefix: 'PG' },
      ]),
    ).toEqual([[1, 'prefixDuplicate', 'PG']]);
    expect(
      problems([
        { connection_id: 'cnx_pg', role: 'source', prefix: 'A' },
        { connection_id: 'cnx_http', role: 'source', prefix: 'A_BASE' },
      ]),
    ).toEqual([[1, 'prefixOverlap', 'A']]);
    const many = Array.from({ length: MAX_CONNECTION_BINDINGS + 1 }, (_, index) => ({
      connection_id: 'cnx_pg',
      role: 'source',
      prefix: `P${index}X`,
    }));
    expect(problems(many)[0]).toEqual([-1, 'tooMany', undefined]);
  });

  it('connexion : du projet, d’un type liable, avec sa destination ; aucune variable déjà dans env', () => {
    expect(problems([{ connection_id: 'cnx_ailleurs', role: 'source', prefix: 'A' }])).toEqual([
      [0, 'connectionUnknown', undefined],
    ]);
    expect(problems([{ connection_id: 'cnx_sftp', role: 'source', prefix: 'A' }])).toEqual([
      [0, 'connectionUnsupported', 'sftp'],
    ]);
    expect(problems([{ connection_id: 'cnx_vide', role: 'source', prefix: 'A' }])).toEqual([
      [0, 'connectionIncomplete', undefined],
    ]);
    expect(
      problems([{ connection_id: 'cnx_pg', role: 'source', prefix: 'PG' }], { PG_PASSWORD: 'x' }),
    ).toEqual([[0, 'envCollision', 'PG_PASSWORD']]);
  });

  it('sans la liste des connexions, seule la forme est jugée (le serveur reste le juge)', () => {
    expect(connectionBindingProblems([{ connection_id: 'cnx_x', role: 'source', prefix: 'A' }])).toEqual([]);
  });

  it('« Utilisée par » : une ligne par liaison, sur la liste des jobs', () => {
    const jobs = [
      {
        id: 'j1',
        name: 'a',
        options: { connection_bindings: [{ connection_id: 'cnx_pg', role: 'source', prefix: 'A' }] },
      },
      {
        id: 'j2',
        name: 'b',
        options: {
          connection_bindings: [
            { connection_id: 'cnx_pg', role: 'destination', prefix: 'OUT' },
            { connection_id: 'cnx_http', role: 'source', prefix: 'API' },
          ],
        },
      },
      { id: 'j3', name: 'c', options: { type: 'python' } },
    ];
    expect(
      jobsBindingConnection(jobs, 'cnx_pg').map(({ job, role, prefix }) => [job.id, role, prefix]),
    ).toEqual([
      ['j1', 'source', 'A'],
      ['j2', 'destination', 'OUT'],
    ]);
    expect(bindingsOf({ connection_bindings: 'pas une liste' })).toEqual([]);
  });

  it('un magasin Ecphoria : URL, clé au Secret du run, locataire, certificat ; jamais la clé d’administration', () => {
    const eco = bindingVariables('ecphoria', 'CORPUS');
    expect(eco.map((variable) => variable.name)).toEqual([
      'CORPUS_TYPE',
      'CORPUS_ROLE',
      'CORPUS_BASE_URL',
      'CORPUS_API_KEY',
      'CORPUS_TENANT',
      'CORPUS_SSLROOTCERT',
    ]);
    expect(eco.find((variable) => variable.name === 'CORPUS_API_KEY')?.kind).toBe('secret');
    expect(eco.find((variable) => variable.name === 'CORPUS_SSLROOTCERT')?.kind).toBe('file');
    expect(
      problems([
        { connection_id: 'cnx_eco', role: 'destination', prefix: 'CORPUS' },
        { connection_id: 'cnx_eco', role: 'source', prefix: 'CORPUS_LECTURE' },
      ]),
    ).toEqual([[1, 'prefixOverlap', 'CORPUS']]);
    expect(problems([{ connection_id: 'cnx_eco', role: 'source', prefix: 'CORPUS' }])).toEqual([]);
    // sans magasin désigné : refusée, comme `ConnectionBindingRules.check`
    expect(problems([{ connection_id: 'cnx_eco_vide', role: 'source', prefix: 'CORPUS' }])).toEqual([
      [0, 'connectionIncomplete', undefined],
    ]);
    // les autres magasins gérés ne se lient toujours pas
    expect(problems([{ connection_id: 'cnx_qdrant', role: 'source', prefix: 'VEC' }])).toEqual([
      [0, 'connectionUnsupported', 'qdrant'],
    ]);
    expect(
      problems([{ connection_id: 'cnx_eco', role: 'source', prefix: 'CORPUS' }], { CORPUS_API_KEY: 'x' }),
    ).toEqual([[0, 'envCollision', 'CORPUS_API_KEY']]);
  });
});
