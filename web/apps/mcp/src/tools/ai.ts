// SPDX-License-Identifier: Apache-2.0
import { z } from 'zod';
import { LOWCODE_LANGUAGES } from './read-data.ts';
import { id, isoDate, pick } from './shared.ts';
import { assertProjectAllowed, defineTool } from './types.ts';

/**
 * La passerelle LLM, le RAG, les assistants et la dérive (ADR 0080 §2 à §5, §7), servis par le
 * contexte `ai` de graal-api. Ce sont des LECTURES au sens du catalogue, même celles qui appellent un
 * `POST` : rien n'est créé ni modifié (une complétion, une recherche, un DAG proposé, une description
 * proposée). Elles ne notifient donc pas — mais elles **consomment le budget de jetons du projet**, et
 * graal-api les journalise (usage LLM, journal d'audit, fil des agents).
 *
 * `describe_table` envoie TOUJOURS `apply: false` : écrire la description reste `set_table_description`,
 * une écriture, notifiée, soumise à la politique de l'agent.
 *
 * Les erreurs de `/llm/v1/**` sont au format OpenAI (`{error: {message, code}}`) ; `toToolErrorPayload`
 * les lit comme les autres, et nomme `llm_quota_exceeded` (429, budget épuisé).
 */

const JSON_TYPE = 'application/json';

/** Alias d'un modèle exposé par la passerelle (`GET /llm/v1/models`). */
const modelName = z
  .string()
  .min(1)
  .max(128)
  .regex(/^[A-Za-z0-9][A-Za-z0-9._:/-]*$/, 'model: letters, digits, ".", "_", ":", "/" or "-" only')
  .describe('Alias of the model (list_llm_models). Omitted: the default model of the gateway.');

const projectId = id('Project charged for the tokens (X-Graal-Project); its budget applies.');

/** Une réponse de complétion au format OpenAI, réduite à ce qu'un agent lit. */
type Completion = {
  id?: string;
  model?: string;
  choices?: Array<{ message?: { role?: string; content?: unknown }; finish_reason?: string }>;
  usage?: { prompt_tokens?: number; completion_tokens?: number; total_tokens?: number };
};

/** Le texte d'un message : une chaîne, ou des parties `{type, text}`. */
export function messageText(content: unknown): string {
  if (typeof content === 'string') return content;
  if (Array.isArray(content)) {
    return content
      .map((part) => (part && typeof part === 'object' && 'text' in part ? String(part.text) : ''))
      .join('');
  }
  return '';
}

/** `X-Graal-Pii-Masked` : combien de données personnelles la passerelle a masquées avant le modèle. */
function piiMasked(response: Response): number | null {
  const raw = response.headers.get('X-Graal-Pii-Masked');
  if (raw === null) return null;
  const value = Number(raw);
  return Number.isFinite(value) ? value : null;
}

const MESSAGE = z.object({
  role: z.enum(['system', 'user', 'assistant']).describe('Role of the message.'),
  content: z.string().min(1).max(32_000).describe('Text of the message.'),
});

export const llmChat = defineTool({
  name: 'llm_chat',
  title: 'Chat with the sovereign LLM gateway',
  description:
    "Send a prompt (or a short conversation) to graal's LLM gateway, which runs on the customer's own models. " +
    'The tokens are charged to the project budget; personal data (e-mails, phone numbers, IBAN, SIRET...) are ' +
    'masked before the model sees them, and `pii_masked` says how many. Returns the text, the model and the ' +
    'token usage. A `llm_quota_exceeded` error means the budget of the project is exhausted: do not retry.',
  readOnly: true,
  inputShape: {
    project_id: projectId,
    prompt: z
      .string()
      .min(1)
      .max(32_000)
      .optional()
      .describe('A single user message. Use either this or `messages`.'),
    messages: z
      .array(MESSAGE)
      .min(1)
      .max(50)
      .optional()
      .describe('The conversation, oldest first. Use either this or `prompt`.'),
    model: modelName.optional(),
    max_tokens: z.number().int().min(1).max(4096).optional().describe('Cap on the answer length, in tokens.'),
    temperature: z.number().min(0).max(2).optional().describe('Sampling temperature (0 = deterministic).'),
  },
  operations: [{ method: 'POST', path: '/llm/v1/chat/completions', operationId: 'createChatCompletion' }],
  async run(context, args) {
    if ((args.prompt === undefined) === (args.messages === undefined)) {
      throw new TypeError('Pass exactly one of `prompt` or `messages`.');
    }
    assertProjectAllowed(context.tenant, args.project_id);
    const messages = args.messages ?? [{ role: 'user' as const, content: args.prompt! }];
    const { data, response } = await context.api.call<Completion>({
      method: 'POST',
      path: '/llm/v1/chat/completions',
      project: args.project_id,
      contentType: JSON_TYPE,
      accept: JSON_TYPE,
      body: {
        messages,
        ...(args.model ? { model: args.model } : {}),
        ...(args.max_tokens === undefined ? {} : { max_tokens: args.max_tokens }),
        ...(args.temperature === undefined ? {} : { temperature: args.temperature }),
      },
    });
    const choice = data?.choices?.[0];
    return {
      project_id: args.project_id,
      model: data?.model ?? null,
      text: messageText(choice?.message?.content),
      finish_reason: choice?.finish_reason ?? null,
      usage: data?.usage ?? null,
      pii_masked: piiMasked(response),
    };
  },
});

export const listLlmModels = defineTool({
  name: 'list_llm_models',
  title: 'List the LLM models of the gateway',
  description:
    'The models the LLM gateway exposes to a project (aliases usable as `model` by llm_chat, ask_documents, ' +
    'generate_pipeline and describe_table), with their capability: chat or embedding.',
  readOnly: true,
  inputShape: { project_id: projectId },
  operations: [{ method: 'GET', path: '/llm/v1/models', operationId: 'listLlmModels' }],
  async run(context, args) {
    assertProjectAllowed(context.tenant, args.project_id);
    const { data } = await context.api.call<{ data?: unknown[] }>({
      method: 'GET',
      path: '/llm/v1/models',
      project: args.project_id,
      accept: JSON_TYPE,
    });
    const models = Array.isArray(data?.data) ? data.data : [];
    return {
      project_id: args.project_id,
      total: models.length,
      models: models.map((model) => pick(model, ['id', 'capability', 'owned_by', 'created'])),
    };
  },
});

export const listRagIndexes = defineTool({
  name: 'list_rag_indexes',
  title: 'List document indexes (RAG)',
  description:
    'The document indexes (RAG) of the tenant, or of one project: their id, name, embedding model, backend ' +
    '(pgvector or portable) and how many documents and chunks they hold. Use an id with search_documents ' +
    'or ask_documents.',
  readOnly: true,
  inputShape: { project_id: id('Project whose indexes to list. Omitted: every readable index.').optional() },
  operations: [{ method: 'GET', path: '/rag/indexes', operationId: 'findRagIndexes' }],
  async run(context, args) {
    const project = args.project_id ?? context.tenant.projectId;
    if (project) assertProjectAllowed(context.tenant, project);
    const { data } = await context.api.call<unknown[]>({
      method: 'GET',
      path: '/rag/indexes',
      query: project ? { project_id: project } : undefined,
      accept: JSON_TYPE,
    });
    const indexes = Array.isArray(data) ? data : [];
    return {
      total: indexes.length,
      indexes: indexes.map((index) =>
        pick(index, [
          'id',
          'project_id',
          'name',
          'description',
          'embedding_model',
          'backend',
          'document_count',
          'chunk_count',
          'updated',
        ]),
      ),
    };
  },
});

const indexId = id('Id of the document index (list_rag_indexes).');
const topK = z.number().int().min(1).max(20).optional().describe('How many chunks to retrieve (1-20).');
/** Un morceau rendu au modèle : borné, pour ne pas noyer le contexte. */
const MAX_CHUNK_CHARS = 4000;

function hit(value: unknown) {
  const out = pick(value, ['n', 'title', 'source', 'document_id', 'chunk_id', 'ordinal', 'score']);
  const content = (value as { content?: unknown } | null)?.content;
  if (typeof content === 'string') {
    out['content'] = content.length > MAX_CHUNK_CHARS ? `${content.slice(0, MAX_CHUNK_CHARS)}…` : content;
    if (content.length > MAX_CHUNK_CHARS) out['truncated'] = true;
  }
  return out;
}

export const searchDocuments = defineTool({
  name: 'search_documents',
  title: 'Search documents (semantic)',
  description:
    'Semantic search in a document index: the chunks closest to the query, numbered, with their document, ' +
    'source and score. Nothing is generated (no LLM answer, only the embedding of the query is computed). ' +
    'Use ask_documents for a sourced answer.',
  readOnly: true,
  inputShape: {
    index_id: indexId,
    query: z.string().min(1).max(4000).describe('What to look for, in natural language.'),
    top_k: topK,
  },
  operations: [{ method: 'POST', path: '/rag/indexes/{indexId}/query', operationId: 'queryRagIndex' }],
  async run(context, args) {
    const { data } = await context.api.call<unknown[]>({
      method: 'POST',
      path: `/rag/indexes/${encodeURIComponent(args.index_id)}/query`,
      contentType: JSON_TYPE,
      accept: JSON_TYPE,
      body: { query: args.query, ...(args.top_k === undefined ? {} : { top_k: args.top_k }) },
    });
    const hits = Array.isArray(data) ? data : [];
    return { index_id: args.index_id, total: hits.length, hits: hits.map(hit) };
  },
});

export const askDocuments = defineTool({
  name: 'ask_documents',
  title: 'Ask a question over documents (sourced answer)',
  description:
    'Answer a question from the documents of an index (RAG): the closest chunks are numbered and given to ' +
    'the model, which must cite them as [n]. Returns the answer, the numbered sources and `cited`, the ' +
    'numbers the answer actually cites. Tokens are charged to the project of the index.',
  readOnly: true,
  inputShape: {
    index_id: indexId,
    question: z.string().min(1).max(4000).describe('The question, in natural language.'),
    top_k: topK,
    model: modelName.optional(),
  },
  operations: [{ method: 'POST', path: '/rag/indexes/{indexId}/chat', operationId: 'askRagIndex' }],
  async run(context, args) {
    const { data } = await context.api.call<{
      answer?: string;
      model?: string;
      sources?: unknown[];
      cited?: number[];
      usage?: unknown;
    }>({
      method: 'POST',
      path: `/rag/indexes/${encodeURIComponent(args.index_id)}/chat`,
      contentType: JSON_TYPE,
      accept: JSON_TYPE,
      body: {
        question: args.question,
        ...(args.top_k === undefined ? {} : { top_k: args.top_k }),
        ...(args.model ? { model: args.model } : {}),
      },
    });
    const sources = Array.isArray(data?.sources) ? data.sources.map(hit) : [];
    const cited = Array.isArray(data?.cited) ? data.cited.filter((n) => Number.isInteger(n)) : [];
    return {
      index_id: args.index_id,
      answer: data?.answer ?? '',
      cited,
      // Une réponse qui ne cite rien n'est pas sourcée : l'agent doit le savoir, pas le deviner.
      sourced: cited.length > 0,
      sources,
      model: data?.model ?? null,
      usage: data?.usage ?? null,
    };
  },
});

export const generatePipeline = defineTool({
  name: 'generate_pipeline',
  title: 'Generate a low-code pipeline from a description',
  description:
    'Turn a need described in natural language into a low-code DAG, constrained by the node schema and then ' +
    'verified by the low-code engine before being returned. `status` is valid (the engine accepted it), ' +
    'invalid (refused, see `error` and `report`) or unverified (engine unreachable). Nothing is saved: to run ' +
    'it, create a job of type lowcode with this DAG as `definition` (create_job, a separate write).',
  readOnly: true,
  inputShape: {
    project_id: projectId,
    description: z
      .string()
      .min(1)
      .max(8000)
      .describe('The pipeline to build: sources, transformations, outputs.'),
    language: z.enum(LOWCODE_LANGUAGES).optional().describe('Target framework of the DAG (default pandas).'),
    model: modelName.optional(),
  },
  operations: [{ method: 'POST', path: '/graphs/generate', operationId: 'generateGraph' }],
  async run(context, args) {
    assertProjectAllowed(context.tenant, args.project_id);
    const { data } = await context.api.call<Record<string, unknown>>({
      method: 'POST',
      path: '/graphs/generate',
      contentType: JSON_TYPE,
      accept: JSON_TYPE,
      body: {
        project_id: args.project_id,
        description: args.description,
        ...(args.language ? { language: args.language } : {}),
        ...(args.model ? { model: args.model } : {}),
      },
    });
    const out = pick(data, ['status', 'dag', 'report', 'error', 'model', 'attempts', 'history']);
    return {
      project_id: args.project_id,
      ...out,
      next_step:
        out['status'] === 'valid'
          ? 'The DAG passed the engine. To run it: create_job with type lowcode and this DAG as definition (a write, subject to the agent policy).'
          : 'The DAG is not verified: refine the description, or fix it and check it with verify_dag.',
    };
  },
});

export const describeTable = defineTool({
  name: 'describe_table',
  title: 'Propose a description for a table',
  description:
    'Propose a description of a catalog table, written by the LLM from its schema, a profile per column and ' +
    'a sample read from the data warehouse. It only PROPOSES (status generated): nothing is written. To save ' +
    'it, call set_table_description (a write, notified, subject to the agent policy).',
  readOnly: true,
  inputShape: {
    project_id: projectId,
    layer_id: id('Layer of the table (id or name, as list_catalog gives it).'),
    database_id: id('Database of the table (id or name).'),
    table: id('Table (id or name).'),
    datawarehouse_id: id('Data warehouse to sample from. Omitted: the default one.').optional(),
    sample_rows: z.number().int().min(1).max(200).optional().describe('Rows to sample (1-200, default 50).'),
    model: modelName.optional(),
  },
  operations: [{ method: 'POST', path: '/assist/tables/describe', operationId: 'describeTable' }],
  async run(context, args) {
    assertProjectAllowed(context.tenant, args.project_id);
    const { data } = await context.api.call<Record<string, unknown>>({
      method: 'POST',
      path: '/assist/tables/describe',
      contentType: JSON_TYPE,
      accept: JSON_TYPE,
      body: {
        project_id: args.project_id,
        layer_id: args.layer_id,
        database_id: args.database_id,
        table: args.table,
        ...(args.datawarehouse_id ? { datawarehouse_id: args.datawarehouse_id } : {}),
        ...(args.sample_rows === undefined ? {} : { sample_rows: args.sample_rows }),
        ...(args.model ? { model: args.model } : {}),
        // Jamais `true` : écrire la description est un geste séparé (set_table_description).
        apply: false,
      },
    });
    return {
      ...pick(data, [
        'table_id',
        'table',
        'description',
        'status',
        'profile',
        'sample_rows',
        'sample_error',
        'model',
      ]),
      next_step:
        'Proposed only. To save it: set_table_description with layer, database, table and this description.',
    };
  },
});

export const getDrift = defineTool({
  name: 'get_drift',
  title: 'Get the drift of a served model',
  description:
    'Drift report of a served model (endpoint): per input and for the prediction, PSI and two-sample ' +
    'Kolmogorov-Smirnov between a reference window (default: the 7 days before the current one) and the ' +
    'current window (default: the last 24 hours). Status stable (PSI < 0.1), warning (< 0.25), drift, or ' +
    'insufficient_data when too few samples were logged.',
  readOnly: true,
  inputShape: {
    endpoint_id: id('Id of the served model (endpoint).'),
    reference_from: isoDate('Start of the reference window (ISO 8601).').optional(),
    reference_to: isoDate('End of the reference window (ISO 8601).').optional(),
    current_from: isoDate('Start of the current window (ISO 8601).').optional(),
    current_to: isoDate('End of the current window (ISO 8601).').optional(),
    bins: z
      .number()
      .int()
      .min(2)
      .max(50)
      .optional()
      .describe('PSI bins for a numeric input (2-50, default 10).'),
  },
  operations: [{ method: 'GET', path: '/endpoints/{endpointId}/drift', operationId: 'getEndpointDrift' }],
  async run(context, args) {
    const query: Record<string, unknown> = {};
    for (const key of ['reference_from', 'reference_to', 'current_from', 'current_to', 'bins'] as const) {
      if (args[key] !== undefined) query[key] = args[key];
    }
    const { data } = await context.api.call<Record<string, unknown>>({
      method: 'GET',
      path: `/endpoints/${encodeURIComponent(args.endpoint_id)}/drift`,
      query,
      accept: JSON_TYPE,
    });
    const features = Array.isArray(data?.['features']) ? (data['features'] as unknown[]) : [];
    const report = pick(data, ['endpoint_id', 'status', 'min_samples', 'reference', 'current']);
    return {
      ...report,
      features: features.map((feature) =>
        pick(feature, ['name', 'kind', 'psi', 'ks', 'p_value', 'status', 'reference_count', 'current_count']),
      ),
      // Ce qui demande l'attention, sans relire chaque ligne.
      drifting: features
        .filter((feature) => ['warning', 'drift'].includes(String((feature as { status?: unknown }).status)))
        .map((feature) => String((feature as { name?: unknown }).name)),
    };
  },
});

export const aiReadTools = [
  llmChat,
  listLlmModels,
  listRagIndexes,
  searchDocuments,
  askDocuments,
  generatePipeline,
  describeTable,
  getDrift,
];
