// SPDX-License-Identifier: Apache-2.0
import { screen, waitFor } from '@testing-library/react';
import type { Edge } from '@xyflow/react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import type { ContractConnection } from '@/features/data/connections/connection-api';
import i18n from '@/i18n';
import { renderWithProviders, stubFetch } from '@/test/render';
import { ConnectionPicker } from './connection-picker';
import {
  acceptsConnection,
  CONNECTION_TARGETS,
  connectionTypeLabel,
  prefillFromConnection,
} from './connection-prefill';
import { toDag } from './dag';
import type { GraalNode } from './graph-flow';
import { NODE_TYPES, type NodeParams, type NodeTypeId } from './node-types';

const PG: ContractConnection = {
  id: 'cnx_pg',
  name: 'pg-conso',
  type: 'postgresql',
  host: 'pg-conso.energie-demo.internal',
  port: 5432,
  database: 'conso',
  schema: 'public',
  username: 'reader',
  secret_id: 'pg-conso',
  ssl_mode: 'require',
};
const SFTP: ContractConnection = {
  id: 'cnx_sftp',
  name: 'sftp-meteo',
  type: 'sftp',
  host: 'sftp.meteo.example.fr',
  port: 22,
  username: 'graal',
  secret_id: 'sftp-meteo',
  host_key: 'SHA256:hjwlXfjRgowPjljvW5onw3VwxXtxtafgb5WymBznFd4',
  path: '/depot',
};
const API: ContractConnection = {
  id: 'cnx_api',
  name: 'api-odre',
  type: 'http',
  base_url: 'https://odre.opendatasoft.com',
  path: '/api/explore/v2.1/catalog/datasets/eco2mix/records?limit=20&lang=fr',
  auth_type: 'bearer',
  secret_id: 'odre-token',
};
const HDFS: ContractConnection = {
  id: 'cnx_hdfs',
  name: 'hdfs-lac',
  type: 'hdfs',
  host: 'namenode.lac.internal',
  port: 9870,
  rpc_port: 8020,
  username: 'graal',
  path: '/data',
};

/** MANAGED connection of a store (ADR 0120): neither host nor secret useful to the DAG, only its id matters. */
const QDRANT: ContractConnection = {
  id: '0e1d3c4b-5a69-4788-9a0b-1c2d3e4f5061',
  name: 'embeddings-docs',
  type: 'qdrant',
  host: 'ds-6c1e0b5f7a2d.graal-warehouses.svc',
  port: 6333,
};

const node = (id: string, nodeType: NodeTypeId, params: NodeParams = {}): GraalNode => ({
  id,
  type: 'graal',
  position: { x: 0, y: 0 },
  data: {
    label: id,
    nodeType,
    kind: NODE_TYPES[nodeType].kind,
    params: { ...NODE_TYPES[nodeType].defaults, ...params },
  },
});
const edge = (source: string, target: string): Edge => ({ id: `${source}-${target}`, source, target });

describe('prefillFromConnection — the connection copied into the node, never referenced', () => {
  it('SQL: host, port, database, schema, user, ${secret:<id>}, TLS; the table stays the node’s', () => {
    const params = prefillFromConnection('readSql', PG, {
      ...NODE_TYPES.readSql.defaults,
      table: 'measurements',
    });
    expect(params).toMatchObject({
      dbms: 'postgresql',
      host: 'pg-conso.energie-demo.internal',
      port: '5432',
      database: 'conso',
      schema: 'public',
      user: 'reader',
      password: '${secret:pg-conso}',
      sslMode: 'require',
      table: 'measurements',
    });
    // The produced DAG does not know the connection: neither its id nor its name.
    const dag = toDag(
      'x',
      [node('src', 'readSql', params), node('out', 'writeJson', { path: '/out/x' })],
      [edge('src', 'out')],
    );
    expect(JSON.stringify(dag)).not.toMatch(/cnx_pg|pg-conso"/u);
    expect(JSON.stringify(dag)).toContain('${secret:pg-conso}');
  });

  it('SFTP: fingerprint and folder from the connection; an already typed path is kept', () => {
    expect(prefillFromConnection('readSftp', SFTP, NODE_TYPES.readSftp.defaults)).toMatchObject({
      host: 'sftp.meteo.example.fr',
      port: '22',
      user: 'graal',
      password: '${secret:sftp-meteo}',
      privateKey: '',
      hostKey: SFTP.host_key,
      path: '/depot',
    });
    expect(
      prefillFromConnection('writeSftp', SFTP, { ...NODE_TYPES.writeSftp.defaults, path: '/export/x.csv' })
        .path,
    ).toBe('/export/x.csv');
  });

  it('REST API: the connection’s query goes into “paramètres”, the secret into the token', () => {
    expect(prefillFromConnection('readHttp', API, NODE_TYPES.readHttp.defaults)).toMatchObject({
      baseUrl: 'https://odre.opendatasoft.com',
      path: '/api/explore/v2.1/catalog/datasets/eco2mix/records',
      query: 'limit=20&lang=fr',
      auth: 'bearer',
      token: '${secret:odre-token}',
      password: '',
    });
  });

  it('HDFS: namenode, WebHDFS and RPC ports; CDC: PostgreSQL only', () => {
    expect(prefillFromConnection('readHdfs', HDFS, NODE_TYPES.readHdfs.defaults)).toMatchObject({
      namenode: 'namenode.lac.internal',
      httpPort: '9870',
      rpcPort: '8020',
      user: 'graal',
      path: '/data',
      kerberos: 'false',
    });
    expect(
      prefillFromConnection(
        'readHdfs',
        { ...HDFS, kerberos_principal: 'graal-svc@LAC', kerberos_service_principal: 'nn/_HOST@LAC' },
        NODE_TYPES.readHdfs.defaults,
      ),
    ).toMatchObject({ kerberos: 'true', user: '', servicePrincipal: 'nn/_HOST@LAC' });
    expect(acceptsConnection('readCdc', PG)).toBe(true);
    expect(acceptsConnection('readCdc', { ...PG, type: 'mysql' })).toBe(false);
    expect(acceptsConnection('readSql', SFTP)).toBe(false);
    expect(acceptsConnection('filter', PG)).toBe(false);
  });
});

describe('ConnectionPicker — choosing a connection in the panel', () => {
  afterEach(() => vi.unstubAllGlobals());

  it('only offers connections of the accepted type, and names the project', async () => {
    stubFetch([{ match: /\/projects\/prj_conso\/connections$/u, body: [PG, SFTP, API, HDFS] }]);
    renderWithProviders(
      <ConnectionPicker
        tenantId="energie-demo"
        projectId="prj_conso"
        projectName="Consommation"
        node={node('src', 'readSftp')}
        onChange={() => {}}
      />,
    );
    await waitFor(() => expect(screen.getByTestId('editor-connection')).toBeTruthy());
    expect(screen.getByTestId('editor-connection').textContent).toContain('Consommation');
    // A single SFTP connection: the closed list displays the prompt text.
    expect(screen.getByRole('combobox').textContent).toContain(i18n.t('editor.connection.placeholder'));
  });

  it('the selector does not take the id of the `connection` parameter of a managed store block (ADR 0120)', async () => {
    stubFetch([{ match: /\/projects\/prj_conso\/connections$/u, body: [QDRANT] }]);
    const { container } = renderWithProviders(
      <ConnectionPicker
        tenantId="energie-demo"
        projectId="prj_conso"
        projectName="Consommation"
        node={node('src', 'readQdrant')}
        onChange={() => {}}
      />,
    );
    await waitFor(() => expect(screen.getByTestId('editor-connection')).toBeTruthy());
    expect(container.querySelector('#field-connection')).toBeNull();
    expect(screen.getByRole('combobox').id).toBe('field-projectConnection');
  });

  it('a managed store block says it REFERENCES the connection; a SQL block, that it copies its values', async () => {
    stubFetch([{ match: /\/projects\/prj_conso\/connections$/u, body: [QDRANT, PG] }]);
    const { unmount } = renderWithProviders(
      <ConnectionPicker
        tenantId="energie-demo"
        projectId="prj_conso"
        projectName="Consommation"
        node={node('src', 'readQdrant')}
        onChange={() => {}}
      />,
    );
    await waitFor(() => expect(screen.getByTestId('editor-connection')).toBeTruthy());
    expect(screen.getByTestId('editor-connection').textContent).toContain(
      i18n.t('editor.connection.helpReference', { project: 'Consommation' }),
    );
    unmount();
    renderWithProviders(
      <ConnectionPicker
        tenantId="energie-demo"
        projectId="prj_conso"
        projectName="Consommation"
        node={node('src', 'readSql')}
        onChange={() => {}}
      />,
    );
    await waitFor(() => expect(screen.getByTestId('editor-connection')).toBeTruthy());
    expect(screen.getByTestId('editor-connection').textContent).toContain(
      i18n.t('editor.connection.help', { project: 'Consommation' }),
    );
  });

  it('no connection of the type: it says so; without a project, nothing; block without a connector, nothing', async () => {
    stubFetch([{ match: /\/projects\/prj_conso\/connections$/u, body: [SFTP] }]);
    const { unmount } = renderWithProviders(
      <ConnectionPicker
        tenantId="energie-demo"
        projectId="prj_conso"
        projectName="Consommation"
        node={node('src', 'readSql')}
        onChange={() => {}}
      />,
    );
    await waitFor(() => expect(screen.getByTestId('editor-connection-none')).toBeTruthy());
    unmount();
    const empty = renderWithProviders(
      <ConnectionPicker
        tenantId="energie-demo"
        projectId={undefined}
        projectName={undefined}
        node={node('src', 'readSql')}
        onChange={() => {}}
      />,
    );
    expect(empty.container.textContent).toBe('');
    empty.unmount();
    const filter = renderWithProviders(
      <ConnectionPicker
        tenantId="energie-demo"
        projectId="prj_conso"
        projectName="Consommation"
        node={node('f', 'filter')}
        onChange={() => {}}
      />,
    );
    expect(filter.container.textContent).toBe('');
  });

  it('an API refusal (403): “unavailable”, without breaking the panel', async () => {
    stubFetch([
      {
        match: /\/projects\/prj_conso\/connections$/u,
        status: 403,
        body: { code: 'FORBIDDEN', message: 'forbidden' },
      },
    ]);
    renderWithProviders(
      <ConnectionPicker
        tenantId="energie-demo"
        projectId="prj_conso"
        projectName="Consommation"
        node={node('src', 'readSql')}
        onChange={() => {}}
      />,
    );
    await waitFor(() => expect(screen.getByTestId('editor-connection-unavailable')).toBeTruthy());
  });
});

describe('connectionTypeLabel — the type shown by the selector', () => {
  it('each type accepted by a block has its own label, in French and English', () => {
    const types = new Set(Object.values(CONNECTION_TARGETS).flat());
    for (const type of types) {
      expect(connectionTypeLabel(type), type).toBe(type);
      for (const lng of ['fr', 'en'])
        expect(i18n.exists(`editor.connection.types.${type}`, { lng }), `${lng}:${type}`).toBe(true);
    }
  });

  it('a managed store connection reads by its engine, no longer “API REST” (ADR 0120)', () => {
    expect(i18n.t(`editor.connection.types.${connectionTypeLabel('qdrant')}`, { lng: 'fr' })).toBe('Qdrant');
    expect(connectionTypeLabel('unknown')).toBe('http');
    expect(connectionTypeLabel(undefined)).toBe('http');
  });
});
