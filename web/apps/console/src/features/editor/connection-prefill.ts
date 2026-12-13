// SPDX-License-Identifier: Apache-2.0
import {
  DATABASE_TYPES,
  type ConnectionType,
  type ContractConnection,
  type DatastoreConnectionType,
} from '@/features/data/connections/connection-api';
import type { NodeParams, NodeTypeId } from './node-types';

/**
 * « Connexion » du panneau de propriétés (lot L07) : une connexion du projet PRÉ-REMPLIT les champs
 * d'une boîte de connecteur — hôte, port, base, utilisateur, référence `${secret:<id>}`… Le DAG ne
 * référence PAS la connexion : il en recopie les champs, et reste exécutable tel quel par le moteur
 * (qui ne connaît pas les connexions). Changer la connexion plus tard ne change donc pas le graphe.
 *
 * Exception (ADR 0120) : une boîte de magasin géré RÉFÉRENCE la connexion (son id, `options.connection`) — le moteur
 * low-code n'en reçoit jamais l'hôte ni le secret, graal-api les remet au run.
 *
 * Aucune valeur secrète ne passe : `DataConnection` ne porte que `secret_id`, le NOM d'un secret de
 * la plateforme, que graal-api remet au run après avoir vérifié ses labels (projet, `hôte:port`).
 */
export const CONNECTION_TARGETS: Partial<
  Record<NodeTypeId, readonly (ConnectionType | DatastoreConnectionType)[]>
> = {
  readSql: DATABASE_TYPES,
  writeTable: DATABASE_TYPES,
  readCdc: ['postgresql'],
  readSftp: ['sftp'],
  writeSftp: ['sftp'],
  readHdfs: ['hdfs'],
  writeHdfs: ['hdfs'],
  readHttp: ['http'],
  // ADR 0120 : la connexion GÉRÉE d'un magasin porte le nom de son moteur ; le DAG n'en garde que l'id.
  readNeo4j: ['neo4j'],
  writeNeo4j: ['neo4j'],
  readQdrant: ['qdrant'],
  writeQdrant: ['qdrant'],
  readMilvus: ['milvus'],
  writeMilvus: ['milvus'],
  readOpenSearch: ['opensearch'],
  writeOpenSearch: ['opensearch'],
};

/**
 * Le type d'une connexion tel que le libelle le sélecteur du panneau (`editor.connection.types.*`). Chaque type que
 * `CONNECTION_TARGETS` accepte a son libellé — un magasin géré (ADR 0120) se lit « Qdrant », pas « API REST » ; un
 * type inconnu retombe sur `http`.
 */
const CONNECTION_TYPE_LABELS = [
  'postgresql',
  'mysql',
  'mariadb',
  'sqlserver',
  'oracle',
  'sftp',
  'hdfs',
  'http',
  'neo4j',
  'qdrant',
  'milvus',
  'opensearch',
  'ecphoria',
] as const;
export type ConnectionTypeLabel = (typeof CONNECTION_TYPE_LABELS)[number];

export const connectionTypeLabel = (type: string | undefined): ConnectionTypeLabel =>
  (CONNECTION_TYPE_LABELS as readonly string[]).includes(type ?? '') ? (type as ConnectionTypeLabel) : 'http';

export const acceptsConnection = (nodeType: NodeTypeId, connection: ContractConnection): boolean =>
  (CONNECTION_TARGETS[nodeType] ?? []).some((type) => type === connection.type);

/**
 * Boîtes de magasin géré (ADR 0120) : le DAG RÉFÉRENCE la connexion par son id (`options.connection`), il n'en
 * recopie pas les valeurs — l'aide du sélecteur le dit autrement que pour les autres boîtes.
 */
export const REFERENCED_CONNECTION_NODES: readonly NodeTypeId[] = [
  'readNeo4j',
  'writeNeo4j',
  'readQdrant',
  'writeQdrant',
  'readMilvus',
  'writeMilvus',
  'readOpenSearch',
  'writeOpenSearch',
];

export const referencesConnection = (nodeType: NodeTypeId): boolean =>
  REFERENCED_CONNECTION_NODES.includes(nodeType);

/** `${secret:<id>}`, ou vide quand la connexion n'a pas de secret. */
export const secretReference = (secretId: string | undefined): string =>
  secretId ? `\${secret:${secretId}}` : '';

const text = (value: string | number | undefined): string => (value === undefined ? '' : String(value));

/** `/api/v1/mesures?limit=20` → chemin et requête (`a=b&c=d`), comme les relit `toDag`. */
function splitPath(path: string | undefined): { path: string; query: string } {
  const value = path ?? '';
  const at = value.indexOf('?');
  return at < 0 ? { path: value, query: '' } : { path: value.slice(0, at), query: value.slice(at + 1) };
}

/**
 * Les paramètres du nœud, complétés par ceux de la connexion. Seuls les champs que la connexion
 * connaît sont écrits ; les autres (table, format, structure…) restent ceux du nœud. Le chemin d'un
 * fichier n'est pris de la connexion que si le nœud n'en a pas encore.
 */
export function prefillFromConnection(
  nodeType: NodeTypeId,
  connection: ContractConnection,
  params: NodeParams,
): NodeParams {
  const secret = secretReference(connection.secret_id);
  switch (nodeType) {
    case 'readSql':
    case 'writeTable':
      return {
        ...params,
        dbms: connection.type ?? params.dbms ?? 'postgresql',
        host: text(connection.host),
        port: text(connection.port),
        database: text(connection.database),
        schema: text(connection.schema),
        user: text(connection.username),
        password: secret,
        sslMode: connection.ssl_mode ?? 'default',
      };
    case 'readCdc':
      return {
        ...params,
        host: text(connection.host),
        port: text(connection.port),
        database: text(connection.database),
        user: text(connection.username),
        password: secret,
      };
    case 'readSftp':
    case 'writeSftp':
      return {
        ...params,
        host: text(connection.host),
        port: text(connection.port ?? 22),
        user: text(connection.username),
        // Le contrat ne dit pas si le secret est un mot de passe ou une clé : mot de passe par défaut,
        // à déplacer dans « Clé privée » le cas échéant (exactement un des deux).
        password: secret,
        privateKey: '',
        hostKey: text(connection.host_key),
        path: params.path?.trim() ? params.path : text(connection.path),
      };
    case 'readHdfs':
    case 'writeHdfs':
      return {
        ...params,
        namenode: text(connection.host),
        httpPort: text(connection.port ?? 9870),
        rpcPort: text(connection.rpc_port ?? 8020),
        // Kerberos (ADR 0105, lot H1) : le run reçoit le ticket de la connexion, pas un utilisateur.
        kerberos: connection.kerberos_principal ? 'true' : 'false',
        user: connection.kerberos_principal ? '' : text(connection.username),
        servicePrincipal: text(connection.kerberos_service_principal),
        path: params.path?.trim() ? params.path : text(connection.path),
      };
    case 'readHttp': {
      const auth = connection.auth_type ?? 'none';
      const { path, query } = splitPath(connection.path);
      return {
        ...params,
        baseUrl: text(connection.base_url),
        ...(path ? { path } : {}),
        ...(query ? { query } : {}),
        auth,
        header: text(connection.auth_header),
        user: auth === 'basic' ? text(connection.username) : '',
        password: auth === 'basic' ? secret : '',
        token: auth === 'bearer' || auth === 'header' ? secret : '',
      };
    }
    // ADR 0120 : un magasin géré se désigne par l'id de sa connexion, jamais par son hôte ni son secret
    // (graal-api pose `LOWCODE_CONN_<ID>_*` dans le pod du run, liaison implicite de l'ADR 0109).
    case 'readNeo4j':
    case 'writeNeo4j':
    case 'readQdrant':
    case 'writeQdrant':
    case 'readMilvus':
    case 'writeMilvus':
    case 'readOpenSearch':
    case 'writeOpenSearch':
      return { ...params, connection: connection.id ?? '' };
    default:
      return params;
  }
}
