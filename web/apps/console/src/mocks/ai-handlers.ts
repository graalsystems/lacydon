// SPDX-License-Identifier: Apache-2.0
import { http, HttpResponse } from 'msw';
import { describeTableMock } from './ai-describe';
import acte3 from '@/features/editor/fixtures/acte3.dag.json';
import { aiDb } from './ai-db';
import { runtimeEnv } from '@/lib/env';
import { forbiddenFor, sansAdmin } from './sans-admin';

/**
 * Handlers MSW du lot L08 (ADR 0080) — passerelle LLM, RAG, assistants, agents gouvernés. Chemins et
 * formes du contrat (`backend/protocol/.../merged.yaml`, tags `llm`, `rag`, `assistant`, `agent`),
 * validés par `handlers.contract.ai.ts`. Le contexte `ai` du backend rend `application/json` ; ses
 * erreurs sont le schéma `Error` en `application/vnd.graal.systems.v1.error+json`.
 *
 * Ce que le mock reproduit du backend, parce que la console en dépend :
 *   - la clé d'API n'est rendue qu'à la création (`POST /llm/keys`) ;
 *   - décider d'une validation exige un jeton de moins de 5 minutes : le jeton fictif
 *     `mock.<tenant>.<epoch>` porte son heure d'émission, au-delà → 401 `REAUTHENTICATION_REQUIRED` ;
 *   - le fil `GET /agent-activity/stream` est un vrai flux SSE (`: connected`, `agent-call`,
 *     `: keep-alive`), qui se FERME au bout d'un moment pour éprouver la reconnexion de la console.
 */
const JSON_HEADERS = { 'Content-Type': 'application/json' };
const ERROR_HEADERS = { 'Content-Type': 'application/vnd.graal.systems.v1.error+json' };
const base = () => runtimeEnv().apiUrl.replace(/\/+$/u, '');
const route = (path: string) => `${base()}${path}`;
const json = (body: unknown, status = 200) =>
  HttpResponse.json(body as never, { status, headers: JSON_HEADERS });
const problem = (status: number, code: string, message: string, headers: Record<string, string> = {}) =>
  HttpResponse.json({ code, message }, { status, headers: { ...ERROR_HEADERS, ...headers } });
const notFound = (code: string, what: string) => problem(404, code, `${what} does not exist`);
const noContent = () => new HttpResponse(null, { status: 204 });
const body = async (request: Request): Promise<Record<string, unknown>> => {
  const text = await request.text();
  return text ? (JSON.parse(text) as Record<string, unknown>) : {};
};
/**
 * La pièce `file` d'un corps multipart. Sous vitest, `formData()` de Node lève sur un corps encodé à
 * la main (même constat que `multipartFiles` de `data-handlers.ts`) : repli sur une lecture du texte.
 */
async function uploadedFile(
  request: Request,
): Promise<{ name: string; type: string; size: number; text: string } | undefined> {
  try {
    const value = (await request.clone().formData()).get('file');
    if (!value || typeof value === 'string') return undefined;
    return { name: value.name, type: value.type, size: value.size, text: await value.text() };
  } catch {
    const raw = await request.text();
    const match =
      /name="file"; filename="([^"]+)"\r\n(?:Content-Type: ([^\r\n]+)\r\n)?\r\n([\s\S]*?)\r\n--/u.exec(raw);
    if (!match) return undefined;
    const [, name = '', type = '', text = ''] = match;
    return { name, type, size: new TextEncoder().encode(text).length, text };
  }
}
const lower = (text: string) => text.charAt(0).toLocaleLowerCase('fr') + text.slice(1);
const param = (request: Request, name: string) => new URL(request.url).searchParams.get(name);

/** Délai des événements du flux SSE en direct (le test de contrat les met à 0). */
export const agentStreamTiming = { intervalMs: 4_000, events: 4, keepAliveMs: 20_000, closeAfterMs: 45_000 };

/** Âge maximal d'une connexion pour décider (5 minutes, `AgentGovernanceManager#reauthentication`). */
export const REAUTH_WINDOW_SECONDS = 300;

/** `mock.<tenant>.<epoch>` → l'heure d'émission ; tout autre jeton est réputé frais. */
export function tokenIssuedAt(authorization: string | null): number | undefined {
  const token = authorization?.replace(/^Bearer\s+/u, '') ?? '';
  const match = /^mock\.[^.]+\.(\d+)$/u.exec(token);
  return match ? Number(match[1]) : undefined;
}

function sseStream(projectId: string | null): ReadableStream<Uint8Array> {
  const encoder = new TextEncoder();
  const timers: ReturnType<typeof setTimeout>[] = [];
  let closed = false;
  return new ReadableStream<Uint8Array>({
    start(controller) {
      const push = (text: string) => {
        if (!closed) controller.enqueue(encoder.encode(text));
      };
      const close = () => {
        if (closed) return;
        closed = true;
        for (const timer of timers) clearTimeout(timer);
        controller.close();
      };
      push(': connected\n\n');
      const { intervalMs, events, keepAliveMs, closeAfterMs } = agentStreamTiming;
      for (let n = 0; n < events; n += 1) {
        const send = () => {
          const event = aiDb.liveEvent(projectId, n);
          push(`id: ${event.id}\nevent: agent-call\ndata: ${JSON.stringify(event)}\n\n`);
        };
        if (intervalMs === 0) send();
        else timers.push(setTimeout(send, intervalMs * (n + 1)));
      }
      if (closeAfterMs === 0) {
        close();
        return;
      }
      timers.push(
        setInterval(() => push(': keep-alive\n\n'), keepAliveMs) as unknown as ReturnType<typeof setTimeout>,
      );
      timers.push(setTimeout(close, closeAfterMs));
    },
    cancel() {
      closed = true;
      for (const timer of timers) clearTimeout(timer);
    },
  });
}

export function aiHandlers() {
  return [
    // --- passerelle : fournisseurs ------------------------------------------------------------
    http.get(route('/llm/providers'), () =>
      sansAdmin() ? forbiddenFor('/llm/admin') : json(aiDb.providers()),
    ),
    http.post(route('/llm/providers'), async ({ request }) => {
      const input = await body(request);
      if (!input['name'] || !input['base_url'])
        return problem(400, 'MISSING_PARAMETER', 'name and base_url are mandatory');
      return json(aiDb.createProvider(input), 201);
    }),
    http.post(route('/llm/providers/:providerId/check'), ({ params }) => {
      const provider = aiDb.provider(String(params['providerId']));
      if (!provider) return notFound('PROVIDER_NOT_FOUND', 'Provider');
      const models = aiDb.models().filter((model) => model.provider_id === provider.id);
      return provider.enabled === false
        ? json({ reachable: false, models: [], error: 'Connection refused (provider disabled)' })
        : json({ reachable: true, models: models.map((model) => model.upstream_model) });
    }),
    http.get(route('/llm/providers/:providerId'), ({ params }) => {
      const provider = aiDb.provider(String(params['providerId']));
      return provider ? json(provider) : notFound('PROVIDER_NOT_FOUND', 'Provider');
    }),
    http.put(route('/llm/providers/:providerId'), async ({ params, request }) => {
      const provider = aiDb.provider(String(params['providerId']));
      if (!provider) return notFound('PROVIDER_NOT_FOUND', 'Provider');
      if (provider.platform) return problem(400, 'PROVIDER_READ_ONLY', 'The platform provider is read-only');
      return json(aiDb.updateProvider(provider, await body(request)));
    }),
    http.delete(route('/llm/providers/:providerId'), ({ params }) => {
      const provider = aiDb.provider(String(params['providerId']));
      if (!provider) return notFound('PROVIDER_NOT_FOUND', 'Provider');
      if (provider.platform) return problem(400, 'PROVIDER_READ_ONLY', 'The platform provider is read-only');
      aiDb.deleteProvider(provider.id);
      return noContent();
    }),

    // --- passerelle : modèles -----------------------------------------------------------------
    // Les modèles appelables par la passerelle (forme OpenAI) : pas besoin de `/llm/admin`.
    http.get(route('/llm/v1/models'), () =>
      json({
        object: 'list',
        data: aiDb
          .models()
          .filter((model) => model.enabled !== false)
          .map((model) => ({
            id: model.name,
            object: 'model',
            owned_by: model.platform ? 'graal' : 'tenant',
            capability: model.capability,
          })),
      }),
    ),
    http.get(route('/llm/models'), () => (sansAdmin() ? forbiddenFor('/llm/admin') : json(aiDb.models()))),
    http.post(route('/llm/models'), async ({ request }) => {
      const input = await body(request);
      if (!aiDb.provider(String(input['provider_id'] ?? '')))
        return notFound('PROVIDER_NOT_FOUND', 'Provider');
      if (aiDb.models().some((model) => model.name === input['name']))
        return problem(409, 'ALREADY_EXISTS', `Model ${String(input['name'])} already exists`);
      return json(aiDb.createModel(input), 201);
    }),
    http.get(route('/llm/models/:modelId'), ({ params }) => {
      const model = aiDb.model(String(params['modelId']));
      return model ? json(model) : notFound('MODEL_NOT_FOUND', 'Model');
    }),
    http.put(route('/llm/models/:modelId'), async ({ params, request }) => {
      const model = aiDb.model(String(params['modelId']));
      if (!model) return notFound('MODEL_NOT_FOUND', 'Model');
      if (model.platform) return problem(400, 'MODEL_READ_ONLY', 'Platform models are read-only');
      return json(aiDb.updateModel(model, await body(request)));
    }),
    http.delete(route('/llm/models/:modelId'), ({ params }) => {
      const model = aiDb.model(String(params['modelId']));
      if (!model) return notFound('MODEL_NOT_FOUND', 'Model');
      if (model.platform) return problem(400, 'MODEL_READ_ONLY', 'Platform models are read-only');
      aiDb.deleteModel(model.id);
      return noContent();
    }),

    // --- passerelle : clés, budgets, journal --------------------------------------------------
    http.get(route('/llm/keys'), ({ request }) => json(aiDb.keys(param(request, 'project_id')))),
    http.post(route('/llm/keys'), async ({ request }) => {
      const input = await body(request);
      if (typeof input['project_id'] !== 'string')
        return problem(400, 'MISSING_PARAMETER', 'project_id is mandatory');
      return json(
        aiDb.createKey({
          project_id: input['project_id'],
          ...(typeof input['name'] === 'string' ? { name: input['name'] } : {}),
          ...(typeof input['expires_in_days'] === 'number'
            ? { expires_in_days: input['expires_in_days'] }
            : {}),
        }),
        201,
      );
    }),
    http.delete(route('/llm/keys/:keyId'), ({ params }) =>
      aiDb.revokeKey(String(params['keyId'])) ? noContent() : notFound('KEY_NOT_FOUND', 'Key'),
    ),
    http.get(route('/llm/budgets'), () => (sansAdmin() ? forbiddenFor('/llm/admin') : json(aiDb.budgets()))),
    http.get(route('/llm/budgets/:projectId'), ({ params }) =>
      json(aiDb.budgetView(String(params['projectId']))),
    ),
    http.put(route('/llm/budgets/:projectId'), async ({ params, request }) => {
      const input = await body(request);
      if (typeof input['token_limit'] !== 'number' || input['token_limit'] < 0)
        return problem(400, 'BUDGET_INVALID', 'token_limit must be a positive number');
      const projectId = String(params['projectId']);
      aiDb.saveBudget(projectId, input as { token_limit: number });
      return json(aiDb.budgetView(projectId));
    }),
    http.delete(route('/llm/budgets/:projectId'), ({ params }) =>
      aiDb.deleteBudget(String(params['projectId'])) ? noContent() : notFound('BUDGET_NOT_FOUND', 'Budget'),
    ),
    http.get(route('/llm/usages'), ({ request }) =>
      json(
        aiDb.usages(
          param(request, 'project_id'),
          param(request, 'since'),
          Number(param(request, 'limit') ?? 200),
        ),
      ),
    ),

    // --- RAG ----------------------------------------------------------------------------------
    http.get(route('/rag/indexes'), ({ request }) => json(aiDb.indexes(param(request, 'project_id')))),
    http.post(route('/rag/indexes'), async ({ request }) => {
      const input = await body(request);
      if (!input['project_id'] || !input['name'])
        return problem(400, 'MISSING_PARAMETER', 'project_id and name are mandatory');
      return json(aiDb.createIndex(input), 201);
    }),
    http.get(route('/rag/indexes/:indexId'), ({ params }) => {
      const index = aiDb.index(String(params['indexId']));
      return index ? json(index) : notFound('RAG_INDEX_NOT_FOUND', 'Index');
    }),
    http.delete(route('/rag/indexes/:indexId'), ({ params }) => {
      if (!aiDb.index(String(params['indexId']))) return notFound('RAG_INDEX_NOT_FOUND', 'Index');
      aiDb.deleteIndex(String(params['indexId']));
      return noContent();
    }),
    http.get(route('/rag/indexes/:indexId/documents'), ({ params }) => {
      if (!aiDb.index(String(params['indexId']))) return notFound('RAG_INDEX_NOT_FOUND', 'Index');
      return json(aiDb.documents(String(params['indexId'])));
    }),
    http.post(route('/rag/indexes/:indexId/documents'), async ({ params, request }) => {
      const index = aiDb.index(String(params['indexId']));
      if (!index) return notFound('RAG_INDEX_NOT_FOUND', 'Index');
      const input = await body(request);
      const content = typeof input['content'] === 'string' ? input['content'] : '';
      if (!content.trim()) return problem(400, 'RAG_DOCUMENT_EMPTY', 'The document holds no text');
      return json(
        aiDb.addDocument(index, {
          title: String(input['title'] ?? 'document'),
          content,
          ...(typeof input['source'] === 'string' ? { source: input['source'] } : {}),
        }),
        201,
      );
    }),
    http.post(route('/rag/indexes/:indexId/files'), async ({ params, request }) => {
      const index = aiDb.index(String(params['indexId']));
      if (!index) return notFound('RAG_INDEX_NOT_FOUND', 'Index');
      const file = await uploadedFile(request);
      if (!file) return problem(400, 'MISSING_PARAMETER', 'Part file is mandatory');
      if (file.size > 20 * 1024 * 1024) return problem(400, 'RAG_DOCUMENT_TOO_LARGE', 'At most 20 MiB');
      if (!/\.(pdf|txt|md|markdown|csv|json|html?)$/iu.test(file.name))
        return problem(400, 'RAG_DOCUMENT_UNSUPPORTED', 'Unsupported format');
      const text = /\.pdf$/iu.test(file.name) ? `Contenu extrait de ${file.name}.` : file.text;
      return json(
        aiDb.addDocument(index, {
          title: file.name.replace(/\.[^.]+$/u, ''),
          content: text || file.name,
          source: file.name,
          mime: file.type || 'text/plain',
          size: file.size,
        }),
        201,
      );
    }),
    http.post(route('/rag/indexes/:indexId/tables'), async ({ params, request }) => {
      const index = aiDb.index(String(params['indexId']));
      if (!index) return notFound('RAG_INDEX_NOT_FOUND', 'Index');
      const input = await body(request);
      const query = typeof input['query'] === 'string' ? input['query'] : '';
      if (!/^\s*(select|with)\b/iu.test(query))
        return problem(400, 'DATAWAREHOUSE_QUERY_FORBIDDEN', 'Only read-only statements are allowed');
      const rows = ['Île-de-France', 'Hauts-de-France', 'Grand Est', 'Occitanie'].map(
        (region, n) => `region=${region} ; consommation_moyenne_mw=${7_200 - n * 1_100}`,
      );
      return json(
        aiDb.addDocument(index, {
          title: typeof input['title'] === 'string' && input['title'] ? input['title'] : 'requête',
          content: rows.join('\n'),
          source: query,
          mime: 'text/csv',
        }),
        201,
      );
    }),
    http.delete(route('/rag/indexes/:indexId/documents/:documentId'), ({ params }) => {
      const index = aiDb.index(String(params['indexId']));
      if (!index) return notFound('RAG_INDEX_NOT_FOUND', 'Index');
      return aiDb.deleteDocument(index, String(params['documentId']))
        ? noContent()
        : notFound('RAG_DOCUMENT_NOT_FOUND', 'Document');
    }),
    http.post(route('/rag/indexes/:indexId/query'), async ({ params, request }) => {
      const indexId = String(params['indexId']);
      if (!aiDb.index(indexId)) return notFound('RAG_INDEX_NOT_FOUND', 'Index');
      const input = await body(request);
      return json(aiDb.search(indexId, String(input['query'] ?? ''), Number(input['top_k'] ?? 5)));
    }),
    http.post(route('/rag/indexes/:indexId/chat'), async ({ params, request }) => {
      const indexId = String(params['indexId']);
      if (!aiDb.index(indexId)) return notFound('RAG_INDEX_NOT_FOUND', 'Index');
      const input = await body(request);
      const question = String(input['question'] ?? '');
      if (/budget épuisé|quota/iu.test(question))
        return problem(429, 'llm_quota_exceeded', 'Token budget exhausted for project', {
          'Retry-After': '120',
        });
      const hits = aiDb
        .search(indexId, question, Number(input['top_k'] ?? 4))
        .map((hit, index) => ({ ...hit, n: index + 1 }));
      const answer =
        hits.length === 0
          ? 'Les documents de l’index ne répondent pas à cette question.'
          : `D’après la documentation, ${lower(hits[0]?.content ?? '').replace(/\.$/u, '')} [1].` +
            (hits[1]
              ? ` Par ailleurs, ${(hits[1].content ?? '').charAt(0).toLocaleLowerCase('fr')}${(hits[1].content ?? '').slice(1).replace(/\.$/u, '')} [2].`
              : '');
      return json({
        answer,
        model: 'mistral-small',
        sources: hits,
        cited: hits.slice(0, 2).map((hit) => hit.n),
        usage: { prompt_tokens: 1_480, completion_tokens: 160, total_tokens: 1_640 },
      });
    }),

    // --- assistants ---------------------------------------------------------------------------
    http.post(route('/assist/code'), async ({ request }) => {
      const input = await body(request);
      const mode = String(input['mode'] ?? 'complete');
      const language = String(input['language'] ?? 'python');
      const code = String(input['code'] ?? '');
      const text =
        mode === 'explain'
          ? `Ce code ${language} lit ses entrées, les filtre puis écrit le résultat. ${code.split('\n').length} ligne(s) analysée(s) ; aucune donnée sensible n’apparaît en clair.`
          : mode === 'generate'
            ? language === 'sql'
              ? 'SELECT region, avg(consommation) AS moyenne\nFROM energie_demo.eco2mix\nGROUP BY region\nORDER BY moyenne DESC;'
              : 'import pandas as pd\n\ndf = pd.read_parquet("s3://energie-demo/raw/eco2mix/")\nresult = df.groupby("region")["consommation"].mean()\nresult.to_frame().to_parquet("s3://energie-demo/curated/moyenne/")\n'
            : '    return df.dropna(subset=["consommation"])\n';
      return json({
        mode,
        language,
        text,
        model: 'qwen-coder',
        usage: { prompt_tokens: 610, completion_tokens: 120, total_tokens: 730 },
      });
    }),
    http.post(route('/graphs/generate'), async ({ request }) => {
      const input = await body(request);
      const description = String(input['description'] ?? '');
      const status = /invalide|erreur/iu.test(description)
        ? 'invalid'
        : /sans moteur/iu.test(description)
          ? 'unverified'
          : 'valid';
      return json({
        status,
        dag: GENERATED_DAG,
        report:
          status === 'valid'
            ? { valid: true, errors: [] }
            : status === 'invalid'
              ? { valid: false, errors: ['filter: colonne région inconnue'] }
              : null,
        error:
          status === 'invalid'
            ? 'filter: colonne région inconnue'
            : status === 'unverified'
              ? 'low-code engine unavailable'
              : null,
        model: 'mistral-small',
        attempts: status === 'invalid' ? 2 : 1,
        history:
          status === 'invalid' ? ['filter: colonne région inconnue', 'réparation : colonne renommée'] : [],
      });
    }),
    http.post(route('/assist/tables/describe'), async ({ request }) =>
      describeTableMock(await body(request)),
    ),

    // --- agents gouvernés ---------------------------------------------------------------------
    http.get(route('/agents'), () => json(aiDb.agents())),
    http.get(route('/agent-policies'), () => json(aiDb.policies())),
    http.post(route('/agent-policies'), async ({ request }) => {
      if (sansAdmin()) return forbiddenFor('/agent/admin');
      const input = await body(request);
      if (typeof input['principal_id'] !== 'string' || !input['principal_id'])
        return problem(400, 'MISSING_PARAMETER', 'principal_id is mandatory');
      if (aiDb.policies().some((policy) => policy.principal_id === input['principal_id']))
        return problem(409, 'ALREADY_EXISTS', `A policy already governs ${input['principal_id']}`);
      return json(aiDb.createPolicy(input), 201);
    }),
    http.post(route('/agent-policies/:policyId/revocation'), async ({ params, request }) => {
      const policy = aiDb.policy(String(params['policyId']));
      if (!policy) return notFound('AGENT_POLICY_NOT_FOUND', 'Policy');
      const input = await body(request);
      return json(aiDb.revoke(policy, typeof input['reason'] === 'string' ? input['reason'] : ''));
    }),
    http.delete(route('/agent-policies/:policyId/revocation'), ({ params }) => {
      const policy = aiDb.policy(String(params['policyId']));
      return policy ? json(aiDb.restore(policy)) : notFound('AGENT_POLICY_NOT_FOUND', 'Policy');
    }),
    http.get(route('/agent-policies/:policyId'), ({ params }) => {
      const policy = aiDb.policy(String(params['policyId']));
      return policy ? json(policy) : notFound('AGENT_POLICY_NOT_FOUND', 'Policy');
    }),
    http.put(route('/agent-policies/:policyId'), async ({ params, request }) => {
      const policy = aiDb.policy(String(params['policyId']));
      if (!policy) return notFound('AGENT_POLICY_NOT_FOUND', 'Policy');
      return json(aiDb.updatePolicy(policy, await body(request)));
    }),
    http.delete(route('/agent-policies/:policyId'), ({ params }) =>
      aiDb.deletePolicy(String(params['policyId']))
        ? noContent()
        : notFound('AGENT_POLICY_NOT_FOUND', 'Policy'),
    ),
    http.get(route('/approvals'), ({ request }) =>
      json(aiDb.approvals(param(request, 'status'), param(request, 'project_id'))),
    ),
    http.get(route('/approvals/:approvalId'), ({ params }) => {
      const approval = aiDb.approval(String(params['approvalId']));
      return approval ? json(approval) : notFound('APPROVAL_NOT_FOUND', 'Approval');
    }),
    ...(['approve', 'reject'] as const).map((decision) =>
      http.post(route(`/approvals/:approvalId/${decision}`), async ({ params, request }) => {
        const approval = aiDb.approval(String(params['approvalId']));
        if (!approval) return notFound('APPROVAL_NOT_FOUND', 'Approval');
        const issued = tokenIssuedAt(request.headers.get('Authorization'));
        if (issued !== undefined && Date.now() / 1000 - issued > REAUTH_WINDOW_SECONDS)
          return problem(
            401,
            'REAUTHENTICATION_REQUIRED',
            'Sign in again (less than 5 minutes ago) to decide an approval',
          );
        if (approval.status !== 'pending')
          return problem(409, 'APPROVAL_NOT_PENDING', `Approval ${approval.id} is ${approval.status}`);
        const input = await body(request);
        const comment =
          typeof input['comment'] === 'string' && input['comment'] ? input['comment'] : undefined;
        return json(aiDb.decide(approval, decision === 'approve' ? 'approved' : 'rejected', comment));
      }),
    ),
    http.get(
      route('/agent-activity/stream'),
      ({ request }) =>
        new HttpResponse(sseStream(param(request, 'project_id')), {
          status: 200,
          headers: { 'Content-Type': 'text/event-stream', 'Cache-Control': 'no-cache' },
        }),
    ),
    http.get(route('/agent-activity'), ({ request }) =>
      json(
        aiDb.events(
          param(request, 'principal_id'),
          param(request, 'project_id'),
          param(request, 'since'),
          Number(param(request, 'limit') ?? 50),
        ),
      ),
    ),
  ];
}

/**
 * DAG renvoyé par « Décrire le pipeline » : le DAG de référence de l'acte 3 (lecture S3, jointure,
 * agrégation, écriture), dans la forme du moteur que `fromDag` sait ouvrir — et que `dag.test.ts`
 * fige contre le schéma du moteur.
 */
export const GENERATED_DAG: Record<string, unknown> = acte3 as Record<string, unknown>;
