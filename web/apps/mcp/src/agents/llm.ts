// SPDX-License-Identifier: Apache-2.0
import { randomUUID } from 'node:crypto';
import { ApiError, parseRetryAfter } from '@graal/api';
import { ConfigError } from '../config.ts';
import type { ToolContext } from '../tools/types.ts';

/**
 * Le modèle des agents intégrés : la passerelle LLM de graal (`POST /llm/v1/chat/completions`,
 * format OpenAI avec `tools` / `tool_calls`), appelée avec le MÊME client REST et la MÊME identité
 * que les outils. Budget du projet, masquage des données personnelles, journal d'usage et politique
 * de l'agent s'appliquent donc aussi aux appels du modèle.
 *
 * `GRAAL_AGENT_LLM_URL` remplace la passerelle par un serveur compatible OpenAI **sur la boucle
 * locale seulement** (ex. un Ollama de poste, `http://127.0.0.1:11435/v1`) : c'est un banc d'essai,
 * pas un mode de production — il contourne budget, masquage et journal. Une adresse hors loopback est
 * refusée.
 */

export type ToolCall = { id: string; type: 'function'; function: { name: string; arguments: string } };

export type ChatMessage =
  | { role: 'system' | 'user'; content: string }
  | { role: 'assistant'; content: string | null; tool_calls?: ToolCall[] }
  | { role: 'tool'; content: string; tool_call_id: string; name?: string };

export type FunctionTool = {
  type: 'function';
  function: { name: string; description: string; parameters: Record<string, unknown> };
};

export type ChatRequest = {
  model?: string | undefined;
  messages: ChatMessage[];
  tools: FunctionTool[];
  max_tokens?: number;
  temperature?: number;
};

export type Usage = { prompt_tokens: number; completion_tokens: number; total_tokens: number };

export type ChatReply = {
  content: string;
  toolCalls: ToolCall[];
  model: string | null;
  usage: Usage;
  finishReason: string | null;
};

export type LlmTransport = {
  /** `gateway` : la passerelle graal ; `direct` : un serveur local (banc d'essai). */
  kind: 'gateway' | 'direct';
  target: string;
  complete: (request: ChatRequest) => Promise<ChatReply>;
};

type RawCompletion = {
  model?: string;
  choices?: Array<{
    message?: { content?: unknown; tool_calls?: unknown };
    finish_reason?: string;
  }>;
  usage?: Partial<Usage>;
};

const LOOPBACK = new Set(['127.0.0.1', '::1', '[::1]', 'localhost']);

function text(content: unknown): string {
  if (typeof content === 'string') return content;
  if (Array.isArray(content)) {
    return content
      .map((part) => (part && typeof part === 'object' && 'text' in part ? String(part.text) : ''))
      .join('');
  }
  return '';
}

/** `tool_calls` normalisés : `arguments` toujours en chaîne JSON, un identifiant toujours présent. */
export function normalizeToolCalls(raw: unknown): ToolCall[] {
  if (!Array.isArray(raw)) return [];
  return raw.flatMap((call, index) => {
    const fn = (call as { function?: { name?: unknown; arguments?: unknown } } | null)?.function;
    if (!fn || typeof fn.name !== 'string') return [];
    const args = typeof fn.arguments === 'string' ? fn.arguments : JSON.stringify(fn.arguments ?? {});
    const id = (call as { id?: unknown }).id;
    return [
      {
        id: typeof id === 'string' && id ? id : `call_${randomUUID().slice(0, 8)}_${index}`,
        type: 'function' as const,
        function: { name: fn.name, arguments: args },
      },
    ];
  });
}

export function toReply(data: RawCompletion | undefined): ChatReply {
  const choice = data?.choices?.[0];
  const usage = data?.usage ?? {};
  const prompt = Number(usage.prompt_tokens ?? 0) || 0;
  const completion = Number(usage.completion_tokens ?? 0) || 0;
  return {
    content: text(choice?.message?.content),
    toolCalls: normalizeToolCalls(choice?.message?.tool_calls),
    model: data?.model ?? null,
    usage: {
      prompt_tokens: prompt,
      completion_tokens: completion,
      total_tokens: Number(usage.total_tokens ?? prompt + completion) || prompt + completion,
    },
    finishReason: choice?.finish_reason ?? null,
  };
}

/** La passerelle graal, sous l'identité de la session (même client que les outils). */
export function gatewayTransport(context: ToolContext, projectId: string): LlmTransport {
  return {
    kind: 'gateway',
    target: `${context.api.apiBaseUrl}/llm/v1/chat/completions`,
    async complete(request) {
      const { data } = await context.api.call<RawCompletion>({
        method: 'POST',
        path: '/llm/v1/chat/completions',
        project: projectId,
        contentType: 'application/json',
        accept: 'application/json',
        body: request,
      });
      return toReply(data);
    },
  };
}

/** Un serveur compatible OpenAI sur la boucle locale (banc d'essai, `GRAAL_AGENT_LLM_URL`). */
export function directTransport(baseUrl: string, apiKey?: string): LlmTransport {
  let url: URL;
  try {
    url = new URL(baseUrl);
  } catch {
    throw new ConfigError(`GRAAL_AGENT_LLM_URL invalide : ${baseUrl}`);
  }
  if (!LOOPBACK.has(url.hostname)) {
    throw new ConfigError(
      `GRAAL_AGENT_LLM_URL=${baseUrl} est refusée : hors de la boucle locale, le modèle d'un agent passe par la passerelle graal (budget, masquage, journal).`,
    );
  }
  const endpoint = `${baseUrl.replace(/\/+$/, '')}/chat/completions`;
  return {
    kind: 'direct',
    target: endpoint,
    async complete(request) {
      const response = await fetch(endpoint, {
        method: 'POST',
        headers: {
          'Content-Type': 'application/json',
          Accept: 'application/json',
          ...(apiKey ? { Authorization: `Bearer ${apiKey}` } : {}),
        },
        body: JSON.stringify(request),
      });
      const raw = await response.text();
      let body: unknown = raw;
      try {
        body = raw ? (JSON.parse(raw) as unknown) : undefined;
      } catch {
        /* corps non JSON : gardé en texte */
      }
      if (!response.ok) {
        throw new ApiError(
          response.status,
          body,
          undefined,
          parseRetryAfter(response.headers.get('Retry-After')),
        );
      }
      return toReply(body as RawCompletion);
    },
  };
}

/** La passerelle, sauf banc d'essai local explicitement demandé. */
export function resolveTransport(
  context: ToolContext,
  projectId: string,
  env: NodeJS.ProcessEnv = process.env,
): LlmTransport {
  const direct = env['GRAAL_AGENT_LLM_URL'];
  return direct ? directTransport(direct, env['GRAAL_AGENT_LLM_KEY']) : gatewayTransport(context, projectId);
}
