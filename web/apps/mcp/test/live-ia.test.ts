// SPDX-License-Identifier: Apache-2.0
import { afterAll, beforeAll, describe, expect, it } from 'vitest';
import { Client } from '@modelcontextprotocol/sdk/client/index.js';
import { InMemoryTransport } from '@modelcontextprotocol/sdk/inMemory.js';
import { TokenProvider } from '../src/auth/token.ts';
import { loadConfig } from '../src/config.ts';
import { openSession } from '../src/server.ts';
import { IA_TOOLS } from './ia-tools.ts';

/**
 * Suite **en direct** des outils de l'ADR 0080 (`ia-tools.ts`) contre le VRAI `graal-api`
 * (contexte `ai`, passerelle sur le composant `llm` du chart) et le VRAI Keycloak.
 *
 * Ignorée sans `GRAAL_MCP_LIVE=1` : `pnpm -C web/apps/mcp test:live:ia`. Elle n'ÉCRIT rien sur la
 * plateforme (aucun outil d'écriture n'est appelé ; `describe_table` envoie `apply: false`), mais
 * elle **consomme des jetons** du budget du projet (llm_chat, ask_documents, generate_pipeline,
 * describe_table, run_agent).
 *
 * Variables (en plus de celles de `live.test.ts` : `GRAAL_API_URL`, `GRAAL_KEYCLOAK_URL`,
 * `GRAAL_MCP_TENANT`, `GRAAL_MCP_REALM`, `GRAAL_MCP_CLIENT_ID`, `GRAAL_MCP_CLIENT_SECRET`) :
 * - `GRAAL_MCP_LIVE_PROJECT_ID` (**obligatoire**) : le projet facturé, où l'Application a `/llm/use` ;
 * - `GRAAL_MCP_LIVE_RAG_INDEX_ID` : un index RAG du projet AVEC au moins un document ; à défaut, le
 *   premier index que `list_rag_indexes` rend pour ce projet (aucun → échec explicite) ;
 * - `GRAAL_MCP_LIVE_RAG_QUESTION` : la question posée à l'index (défaut : générique) ;
 * - `GRAAL_MCP_LIVE_MODEL` : l'alias de modèle (défaut : le modèle par défaut de la passerelle) ;
 * - `GRAAL_MCP_LIVE_ENDPOINT_ID` : un modèle servi avec des échantillons ; à défaut, un identifiant
 *   inconnu doit répondre **404** (la route est servie, pas un 501) ;
 * - `GRAAL_MCP_LIVE_TABLE` = `couche/base/table` : la table à décrire ; à défaut, le test est sauté
 *   (et le dit).
 *
 * Ce que cette suite NE prouve PAS : la boucle complète de validation humaine (202 → décision d'un
 * approbateur ré-authentifié dans la console → rejeu `X-Graal-Approval`). Elle demande un humain ;
 * le pendant automatisé est `AgentGovernanceContextTest` côté backend et `tools-ia.test.ts` ici.
 */
const LIVE = process.env['GRAAL_MCP_LIVE'] === '1';
const env = process.env;
const TENANT = env['GRAAL_MCP_TENANT'] ?? 'graal-admin';
const PROJECT = env['GRAAL_MCP_LIVE_PROJECT_ID'] ?? '';
const MODEL = env['GRAAL_MCP_LIVE_MODEL'];
const ENDPOINT = env['GRAAL_MCP_LIVE_ENDPOINT_ID'];
const TABLE = env['GRAAL_MCP_LIVE_TABLE'];
const QUESTION = env['GRAAL_MCP_LIVE_RAG_QUESTION'] ?? 'De quoi parlent ces documents ?';

// eslint-disable-next-line @typescript-eslint/no-explicit-any -- charges utiles d'outils : JSON libre, lu dans les assertions
type Payload = any;
type Result = { payload: Payload; isError: boolean };

let client: Client;
let closeAll: () => Promise<void>;
const greens = new Set<string>();

async function call(name: string, args: Record<string, unknown> = {}): Promise<Result> {
  const result = await client.callTool({ name, arguments: args });
  const text = (result.content as Array<{ text?: string }>)[0]?.text ?? '';
  return { payload: text ? JSON.parse(text) : undefined, isError: result.isError === true };
}

/** Un appel qui DOIT réussir : toute erreur (501 compris) fait échouer, avec de quoi comprendre. */
function ok(tool: string, result: Result): Payload {
  if (result.isError) {
    const p = result.payload ?? {};
    throw new Error(
      `${tool} : HTTP ${p.status ?? '?'} ${p.kind ?? ''} ${p.code ?? ''} : ${p.message ?? JSON.stringify(p)}`,
    );
  }
  if (result.payload?.status === 'pending_approval') {
    throw new Error(
      `${tool} : la politique de l'agent exige une validation (${result.payload.approval_id}) — lever cette règle pour la suite.`,
    );
  }
  return result.payload;
}

const model = MODEL ? { model: MODEL } : {};

describe.skipIf(!LIVE)('outils IA contre le VRAI graal-api (ADR 0080)', () => {
  beforeAll(async () => {
    if (!PROJECT)
      throw new Error('GRAAL_MCP_LIVE_PROJECT_ID est obligatoire (projet où l’Application a /llm/use).');
    const config = loadConfig();
    const server = openSession(config, new TokenProvider(config), TENANT);
    const [clientTransport, serverTransport] = InMemoryTransport.createLinkedPair();
    client = new Client({ name: 'suite-live-ia', version: '0.0.0' });
    await Promise.all([server.connect(serverTransport), client.connect(clientTransport)]);
    closeAll = async () => {
      await client.close();
      await server.close();
    };
  });
  afterAll(async () => {
    await closeAll?.();
  });

  it('list_llm_models : au moins un modèle de chat', async () => {
    const payload = ok('list_llm_models', await call('list_llm_models', { project_id: PROJECT }));
    expect(payload.models.some((m: { capability?: string }) => m.capability === 'chat')).toBe(true);
    greens.add('list_llm_models');
  });

  it('llm_chat : une réponse non vide, de l’usage, et le masquage compté', async () => {
    const payload = ok(
      'llm_chat',
      await call('llm_chat', {
        project_id: PROJECT,
        prompt: 'Réponds en un mot : quelle est la capitale de la France ? Contact : test.live@example.fr',
        max_tokens: 32,
        temperature: 0,
        ...model,
      }),
    );
    expect(payload.text.trim().length).toBeGreaterThan(0);
    expect(payload.usage?.total_tokens).toBeGreaterThan(0);
    expect(payload.pii_masked).toBeGreaterThanOrEqual(1);
    greens.add('llm_chat');
  });

  let indexId = env['GRAAL_MCP_LIVE_RAG_INDEX_ID'];

  it('list_rag_indexes : les index du projet', async () => {
    const payload = ok('list_rag_indexes', await call('list_rag_indexes', { project_id: PROJECT }));
    indexId ??= payload.indexes[0]?.id;
    if (!indexId)
      throw new Error(
        'Aucun index RAG dans le projet : en créer un (POST /rag/indexes + un document) ou poser GRAAL_MCP_LIVE_RAG_INDEX_ID.',
      );
    greens.add('list_rag_indexes');
  });

  it('search_documents : au moins un morceau', async () => {
    const payload = ok(
      'search_documents',
      await call('search_documents', { index_id: indexId, query: QUESTION, top_k: 3 }),
    );
    expect(payload.total).toBeGreaterThan(0);
    greens.add('search_documents');
  });

  it('ask_documents : une réponse et des sources numérotées', async () => {
    const payload = ok(
      'ask_documents',
      await call('ask_documents', { index_id: indexId, question: QUESTION, ...model }),
    );
    expect(payload.answer.trim().length).toBeGreaterThan(0);
    expect(payload.sources.length).toBeGreaterThan(0);
    greens.add('ask_documents');
  });

  it('generate_pipeline : un DAG et un statut du moteur', async () => {
    const payload = ok(
      'generate_pipeline',
      await call('generate_pipeline', {
        project_id: PROJECT,
        description:
          'Lire le fichier CSV s3://raw/eco2mix.csv, garder les lignes où region vaut Grand Est, écrire en parquet dans s3://gold/grand-est.parquet',
        ...model,
      }),
    );
    expect(['valid', 'invalid', 'unverified']).toContain(payload.status);
    // Un petit modèle peut rendre un JSON illisible deux fois de suite : `invalid` sans DAG est alors la
    // réponse HONNÊTE, avec la raison (mesuré le 11/10 avec Qwen2.5-0.5B : un essai sur deux). Sinon, un DAG.
    if (payload.status === 'invalid') {
      expect(String(payload.error ?? '').length, JSON.stringify(payload)).toBeGreaterThan(0);
      expect(payload.attempts).toBe(2);
    } else {
      expect(payload.dag).toBeTruthy();
    }
    greens.add('generate_pipeline');
  }, 180_000); // modèle CPU puis vérification par le moteur low-code : jusqu'à deux allers-retours

  it.skipIf(!TABLE)('describe_table : une description PROPOSÉE (status generated)', async () => {
    const [layer, database, table] = (TABLE ?? '').split('/');
    const payload = ok(
      'describe_table',
      await call('describe_table', {
        project_id: PROJECT,
        layer_id: layer,
        database_id: database,
        table,
        ...model,
      }),
    );
    expect(payload.status).toBe('generated');
    expect(payload.description.trim().length).toBeGreaterThan(0);
    greens.add('describe_table');
  });

  it('get_drift : un rapport, ou 404 pour un modèle servi inconnu (route servie, pas 501)', async () => {
    if (ENDPOINT) {
      const payload = ok('get_drift', await call('get_drift', { endpoint_id: ENDPOINT }));
      expect(['stable', 'warning', 'drift', 'insufficient_data']).toContain(payload.status);
    } else {
      const { isError, payload } = await call('get_drift', { endpoint_id: 'ep-inconnu-suite-live' });
      expect(isError).toBe(true);
      expect(payload.status, JSON.stringify(payload)).toBe(404);
    }
    greens.add('get_drift');
  });

  it('list_agents et list_agent_activity : servis (liste, ou refus RBAC nommé pour un agent sans /agent/read)', async () => {
    // Lire la gouvernance exige /agent/read ou /agent/admin sur le locataire : un agent ne les porte pas
    // d'office (Tenant Administrator seulement). Un 403 qui NOMME ce droit prouve la route et le contrôle ;
    // un 501 ou un 404 resterait rouge.
    for (const [tool, field, args] of [
      ['list_agents', 'agents', {}],
      ['list_agent_activity', 'events', { limit: 10 }],
    ] as const) {
      const result = await call(tool, args);
      if (result.isError) {
        expect(result.payload.status, JSON.stringify(result.payload)).toBe(403);
        expect(JSON.stringify(result.payload)).toContain('/agent/read');
      } else {
        expect(Array.isArray(ok(tool, result)[field])).toBe(true);
      }
      greens.add(tool);
    }
  });

  it('get_approval_status : une validation inconnue → 404 nommé', async () => {
    const { isError, payload } = await call('get_approval_status', {
      approval_id: 'apr-inconnue-suite-live',
    });
    expect(isError).toBe(true);
    expect(payload).toMatchObject({ status: 404 });
    greens.add('get_approval_status');
  });

  it('run_agent data-engineer : la boucle tourne sur la passerelle, sans erreur du modèle', async () => {
    const payload = ok(
      'run_agent',
      await call('run_agent', {
        agent: 'data-engineer',
        project_id: PROJECT,
        input: 'Un pipeline qui lit s3://raw/eco2mix.csv, garde la région Grand Est et écrit en parquet.',
        max_steps: 4,
        ...model,
      }),
    );
    expect(payload.llm.kind).toBe('gateway');
    expect(payload.status, JSON.stringify(payload.error ?? {})).not.toBe('llm_error');
    expect(payload.status).not.toBe('pending_approval');
    greens.add('run_agent');
  }, 180_000);

  it('bilan : chaque outil de l’ADR 0080 a un test vert (describe_table seulement si GRAAL_MCP_LIVE_TABLE)', () => {
    const expected = IA_TOOLS.filter((name) => name !== 'describe_table' || TABLE);
    expect(expected.filter((name) => !greens.has(name))).toEqual([]);
  });
});
