// SPDX-License-Identifier: Apache-2.0
import { describe, expect, it } from 'vitest';
import { rememberedOrOnlyProject as editorProject } from '@/features/shell/current-project';
import { visibleFieldsOf } from './step-types';
import { gatewayModelOptions } from './use-step-options';

const sourceOfModel = (task: Record<string, unknown>) =>
  visibleFieldsOf(task)
    .filter((field) => field.key === 'model')
    .map((field) => field.source ?? 'text');

describe('modèle d’une étape et quatre yeux', () => {
  it('fournisseur llm : la liste de la passerelle ; serveur compatible OpenAI : un nom libre', () => {
    expect(sourceOfModel({ type: 'agent', provider: 'llm' })).toEqual(['llmModels']);
    expect(sourceOfModel({ type: 'agent' })).toEqual(['llmModels']);
    expect(sourceOfModel({ type: 'agent', provider: 'a2a' })).toEqual([]);
    expect(sourceOfModel({ type: 'inference', provider: 'llm' })).toEqual(['llmModels']);
    expect(sourceOfModel({ type: 'inference', provider: 'openai' })).toEqual(['text']);
    expect(sourceOfModel({ type: 'inference', provider: 'endpoint' })).toEqual([]);
  });

  it('une approbation a sa case « quatre yeux »', () => {
    const field = visibleFieldsOf({ type: 'approval' }).find((item) => item.key === 'forbid_self_approval');
    expect(field).toMatchObject({ kind: 'switch', codec: 'bool' });
  });

  it('les modèles de la passerelle : chat d’abord, capacité au libellé, sans identifiant écarté', () => {
    expect(
      gatewayModelOptions([
        { id: 'bge-m3', capability: 'embedding' },
        { id: 'qwen-coder', capability: 'chat' },
        { capability: 'chat' },
        { id: 'mistral-small', capability: 'chat' },
      ]),
    ).toEqual([
      { value: 'mistral-small', label: 'mistral-small · chat' },
      { value: 'qwen-coder', label: 'qwen-coder · chat' },
      { value: 'bge-m3', label: 'bge-m3 · embedding' },
    ]);
    expect(gatewayModelOptions(undefined)).toBeUndefined();
  });
});

describe('« Nouveau workflow » hors projet', () => {
  it('le dernier projet ouvert, sinon le seul, sinon il faut choisir', () => {
    expect(editorProject(['a', 'b'], 'b')).toBe('b');
    expect(editorProject(['a', 'b'], 'disparu')).toBeUndefined();
    expect(editorProject(['a'], undefined)).toBe('a');
    expect(editorProject(['a', 'b'], undefined)).toBeUndefined();
  });
});
