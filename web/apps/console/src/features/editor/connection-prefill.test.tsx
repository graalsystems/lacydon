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
  username: 'lecteur',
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
  secret_id: 'odre-jeton',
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

/** Connexion GÉRÉE d'un magasin (ADR 0120) : ni hôte ni secret utiles au DAG, seul son id compte. */
const QDRANT: ContractConnection = {
  id: '0e1d3c4b-5a69-4788-9a0b-1c2d3e4f5061',
  name: 'embeddings-docs',
  type: 'qdrant',
  host: 'ds-6c1e0b5f7a2d.graal-entrepots.svc',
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

describe('prefillFromConnection — la connexion recopiée dans le nœud, jamais référencée', () => {
  it('SQL : hôte, port, base, schéma, utilisateur, ${secret:<id>}, TLS ; la table reste celle du nœud', () => {
    const params = prefillFromConnection('readSql', PG, { ...NODE_TYPES.readSql.defaults, table: 'mesures' });
    expect(params).toMatchObject({
      dbms: 'postgresql',
      host: 'pg-conso.energie-demo.internal',
      port: '5432',
      database: 'conso',
      schema: 'public',
      user: 'lecteur',
      password: '${secret:pg-conso}',
      sslMode: 'require',
      table: 'mesures',
    });
    // Le DAG produit ne connaît pas la connexion : ni son id, ni son nom.
    const dag = toDag(
      'x',
      [node('src', 'readSql', params), node('out', 'writeJson', { path: '/out/x' })],
      [edge('src', 'out')],
    );
    expect(JSON.stringify(dag)).not.toMatch(/cnx_pg|pg-conso"/u);
    expect(JSON.stringify(dag)).toContain('${secret:pg-conso}');
  });

  it('SFTP : empreinte et dossier de la connexion ; un chemin déjà saisi est gardé', () => {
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

  it('API REST : la requête de la connexion passe dans « paramètres », le secret dans le jeton', () => {
    expect(prefillFromConnection('readHttp', API, NODE_TYPES.readHttp.defaults)).toMatchObject({
      baseUrl: 'https://odre.opendatasoft.com',
      path: '/api/explore/v2.1/catalog/datasets/eco2mix/records',
      query: 'limit=20&lang=fr',
      auth: 'bearer',
      token: '${secret:odre-jeton}',
      password: '',
    });
  });

  it('HDFS : namenode, ports WebHDFS et RPC ; CDC : PostgreSQL seulement', () => {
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

describe('ConnectionPicker — le choix d’une connexion dans le panneau', () => {
  afterEach(() => vi.unstubAllGlobals());

  it('ne propose que les connexions du type accepté, et nomme le projet', async () => {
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
    // Une seule connexion SFTP : la liste fermée affiche le texte d'invite.
    expect(screen.getByRole('combobox').textContent).toContain(i18n.t('editor.connection.placeholder'));
  });

  it('le sélecteur ne prend pas l’id du paramètre `connection` d’une boîte de magasin géré (ADR 0120)', async () => {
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

  it('une boîte de magasin géré dit qu’elle RÉFÉRENCE la connexion ; une boîte SQL, qu’elle en recopie les valeurs', async () => {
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

  it('aucune connexion du type : il le dit ; sans projet, rien ; boîte sans connecteur, rien', async () => {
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

  it('un refus de l’API (403) : « indisponible », sans casser le panneau', async () => {
    stubFetch([
      {
        match: /\/projects\/prj_conso\/connections$/u,
        status: 403,
        body: { code: 'FORBIDDEN', message: 'interdit' },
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

describe('connectionTypeLabel — le type affiché par le sélecteur', () => {
  it('chaque type accepté par une boîte a son propre libellé, en français et en anglais', () => {
    const types = new Set(Object.values(CONNECTION_TARGETS).flat());
    for (const type of types) {
      expect(connectionTypeLabel(type), type).toBe(type);
      for (const lng of ['fr', 'en'])
        expect(i18n.exists(`editor.connection.types.${type}`, { lng }), `${lng}:${type}`).toBe(true);
    }
  });

  it('une connexion gérée de magasin se lit par son moteur, plus « API REST » (ADR 0120)', () => {
    expect(i18n.t(`editor.connection.types.${connectionTypeLabel('qdrant')}`, { lng: 'fr' })).toBe('Qdrant');
    expect(connectionTypeLabel('inconnu')).toBe('http');
    expect(connectionTypeLabel(undefined)).toBe('http');
  });
});
