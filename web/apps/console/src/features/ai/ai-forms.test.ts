// SPDX-License-Identifier: Apache-2.0
import { toJsonPatch } from '@graal/api';
import { describe, expect, it } from 'vitest';
import i18n from '@/i18n';
import {
  partialFromPatch,
  policyDefaults,
  policySchema,
  policyValuesOf,
  toCodeAssistPayload,
  toPolicyEdit,
  toPolicyPayload,
  toProviderEdit,
  toProviderPayload,
} from './ai-forms';
import { jobCode } from './assist/job-code-assistant';
import { importGenerated } from './assist/pipeline-dialog';
import { GENERATED_DAG } from '@/mocks/ai-handlers';
import type { AgentPolicy } from './agents/agents-api';
import type { LlmProvider } from './llm/llm-api';

const t = i18n.t.bind(i18n);

describe('PUT partiel à partir d’un JSON Patch', () => {
  it('seules les clés de premier niveau touchées partent, avec leur valeur entière', () => {
    const original = { name: 'a', allowed_operations: ['find*', 'get*'], description: 'x' };
    const next = { name: 'a', allowed_operations: ['find*', 'list*'] };
    const partial = partialFromPatch(toJsonPatch(original, next), next);
    expect(partial).toEqual({ allowed_operations: ['find*', 'list*'], description: null });
  });

  it('sans modification, rien ne part', () => {
    const original = { name: 'a' };
    expect(partialFromPatch(toJsonPatch(original, { ...original }), original)).toEqual({});
  });
});

describe('fournisseur : la clé d’API ne part que sur un geste explicite', () => {
  const provider: LlmProvider = {
    id: 'p',
    name: 'Ollama',
    kind: 'ollama',
    base_url: 'http://o:11434/v1',
    has_api_key: true,
    enabled: true,
  };
  const values = {
    name: 'Ollama',
    kind: 'ollama',
    baseUrl: 'http://o:11434/v1',
    apiKey: '',
    removeApiKey: false,
    enabled: true,
    description: '',
  };

  it('création : clé saisie envoyée telle quelle (jamais rognée), absente sinon', () => {
    expect(toProviderPayload({ ...values, apiKey: ' a b ' }).api_key).toBe(' a b ');
    expect('api_key' in toProviderPayload(values)).toBe(false);
  });

  it('édition : champ vide = la clé scellée reste ; « retirer » = null ; nouvelle clé = remplacée', () => {
    const partial = (v: typeof values) => {
      const next = toProviderEdit(provider, v);
      return partialFromPatch(toJsonPatch({ ...provider, description: '' }, next), next);
    };
    expect(partial(values)).toEqual({});
    expect(partial({ ...values, removeApiKey: true })).toEqual({ api_key: null });
    expect(partial({ ...values, apiKey: 'neuve' })).toEqual({ api_key: 'neuve' });
  });
});

describe('politique d’agent', () => {
  it('listes vides = aucune restriction (null), plages horaires et jours ISO', () => {
    const payload = toPolicyPayload({
      ...policyDefaults(),
      principalId: ' agent-mcp ',
      allowedProjects: ['', ' '],
      hoursFrom: 7,
      hoursTo: 20,
      days: ['1', '5', ''],
    });
    expect(payload).toMatchObject({
      principal_id: 'agent-mcp',
      allowed_operations: ['find*', 'get*'],
      allowed_projects: null,
      approval_operations: ['delete*'],
      max_requests_per_hour: 120,
      active_hours: { from: 7, to: 20, days: [1, 5] },
    });
  });

  it('jours hors de 1 à 7, ou une seule borne horaire : refusé', () => {
    const schema = policySchema(t, 'create');
    expect(schema.safeParse({ ...policyDefaults(), principalId: 'x', days: ['8'] }).success).toBe(false);
    expect(schema.safeParse({ ...policyDefaults(), principalId: 'x', hoursFrom: 8 }).success).toBe(false);
    expect(
      schema.safeParse({ ...policyDefaults(), principalId: 'x', hoursFrom: 8, hoursTo: 18 }).success,
    ).toBe(true);
  });

  it('édition : le clientId ne part jamais, une politique rouverte sans changement n’émet rien', () => {
    const policy: AgentPolicy = {
      id: 'pol',
      principal_id: 'agent-mcp',
      name: 'agent-mcp',
      description: null,
      allowed_operations: ['find*'],
      allowed_projects: null,
      max_requests_per_hour: 120,
      active_hours: { from: 7, to: 20, days: [1, 2] },
      approval_operations: null,
    };
    const unchanged = toPolicyEdit(policy, policyValuesOf(policy));
    expect(toJsonPatch(policy, unchanged)).toEqual([]);
    const changed = toPolicyEdit(policy, { ...policyValuesOf(policy), maxRequestsPerHour: 60 });
    expect(partialFromPatch(toJsonPatch(policy, changed), changed)).toEqual({ max_requests_per_hour: 60 });
  });
});

describe('garde-fous de calcul d’une politique', () => {
  it('saisie → contrat : seuls les champs posés partent, rien posé = null (efface)', () => {
    const empty = toPolicyPayload({ ...policyDefaults(), principalId: 'agent-mcp' });
    expect(empty.compute_limits).toBeNull();
    const payload = toPolicyPayload({
      ...policyDefaults(),
      principalId: 'agent-mcp',
      allowedInstanceTypes: ['Standard_*'],
      maxRunDurationSeconds: 3600,
      maxConcurrentRuns: 2,
      maxRunCost: '5,50',
      maxDailyCost: '',
    });
    expect(payload.compute_limits).toEqual({
      allowed_instance_types: ['Standard_*'],
      max_run_duration_seconds: 3600,
      max_concurrent_runs: 2,
      max_run_cost: 5.5,
    });
  });

  it('un montant invalide et une durée hors bornes sont refusés ; une politique rouverte n’émet rien', () => {
    const schema = policySchema(((key: string) => key) as never, 'create');
    const base = { ...policyDefaults(), principalId: 'x' };
    expect(schema.safeParse({ ...base, maxRunCost: 'cher' }).success).toBe(false);
    expect(schema.safeParse({ ...base, maxRunCost: '4.5' }).success).toBe(true);
    expect(schema.safeParse({ ...base, maxRunDurationSeconds: 10 }).success).toBe(false);
    const policy: AgentPolicy = {
      id: 'pol',
      principal_id: 'agent-mcp',
      name: 'agent-mcp',
      description: null,
      allowed_operations: null,
      allowed_projects: null,
      max_requests_per_hour: null,
      active_hours: null,
      approval_operations: null,
      compute_limits: { allowed_job_types: ['bash'], max_run_cost: 5, max_concurrent_runs: 3 },
    };
    expect(toJsonPatch(policy, toPolicyEdit(policy, policyValuesOf(policy)))).toEqual([]);
  });
});

describe('assistants', () => {
  it('complétion sans curseur : à la fin du code ; génération : pas de code envoyé', () => {
    expect(
      toCodeAssistPayload('prj', { mode: 'complete', language: 'python', code: 'abc', instruction: '' }),
    ).toEqual({
      project_id: 'prj',
      mode: 'complete',
      language: 'python',
      code: 'abc',
      cursor: 3,
    });
    expect(
      toCodeAssistPayload('prj', {
        mode: 'generate',
        language: 'sql',
        code: 'ignoré',
        instruction: ' Une requête ',
      }),
    ).toEqual({ project_id: 'prj', mode: 'generate', language: 'sql', instruction: 'Une requête' });
  });

  it('le script d’un job est relu tel quel, son langage déduit du type', () => {
    expect(jobCode({ type: 'bash', lines: ['echo 1', 'echo 2'] })).toEqual({
      code: 'echo 1\necho 2',
      language: 'bash',
    });
    expect(jobCode({ type: 'trino', query: 'SELECT 1' })).toEqual({ code: 'SELECT 1', language: 'sql' });
    expect(jobCode(undefined)).toEqual({ code: '', language: 'python' });
  });

  it('le DAG proposé s’ouvre dans le canevas ; un DAG que fromDag refuse est NOMMÉ, pas chargé', () => {
    const imported = importGenerated(GENERATED_DAG);
    expect(imported.ok).toBe(true);
    if (imported.ok) expect(imported.nodes.length).toBeGreaterThan(1);
    const refused = importGenerated({
      id: 'x',
      tasks: [{ id: 'mystere', type: 'inconnue', dependency: [], params: {} }],
    });
    expect(refused.ok).toBe(false);
  });
});
