// SPDX-License-Identifier: Apache-2.0
import type { TFunction } from 'i18next';
import { z } from 'zod';
import type { ContractWorkflowInput } from '@/api/contract';
import type { FieldSpec, FormValues } from '@/components/patterns';
import { matchesInputType } from './workflow-graph';

/**
 * « Lancer avec paramètres » (ADR 0102 §4) : le formulaire est généré depuis les `inputs` déclarés du
 * workflow. Les valeurs partent en `parameters` (`nom=valeur`) du run ; une valeur laissée vide n'est
 * pas envoyée — le serveur pose alors le défaut, et refuse (400 `WORKFLOW_INVALID`) un obligatoire absent.
 */
export const inputKey = (name: string) => `param:${name}`;

export const PLACEHOLDERS: Record<string, string> = {
  number: '42',
  json: '["IDF", "BRE"]',
  date: '2026-11-03',
};

export function inputFields(t: TFunction, inputs: readonly ContractWorkflowInput[]): FieldSpec[] {
  return inputs.map((input): FieldSpec => {
    const base = {
      name: inputKey(input.name),
      label: input.name,
      required: input.required === true,
      description: [
        input.description,
        t(`workflowEditor.inputs.types.${typeOf(input)}`),
        input.default !== undefined && input.default !== ''
          ? t('workflowEditor.launch.defaultValue', { value: input.default })
          : undefined,
      ]
        .filter(Boolean)
        .join(' · '),
    };
    if (input.enum && input.enum.length > 0)
      return {
        ...base,
        kind: 'select',
        options: input.enum.map((value) => ({ value, label: value })),
      };
    if (typeOf(input) === 'boolean') return { ...base, kind: 'switch' };
    if (typeOf(input) === 'json')
      return { ...base, kind: 'textarea', rows: 3, wide: true, placeholder: PLACEHOLDERS['json']! };
    return {
      ...base,
      kind: 'text',
      ...(PLACEHOLDERS[typeOf(input)] ? { placeholder: PLACEHOLDERS[typeOf(input)]! } : {}),
    };
  });
}

const typeOf = (input: ContractWorkflowInput): 'string' | 'number' | 'boolean' | 'json' | 'date' => {
  const type = input.type ?? 'string';
  return type === 'number' || type === 'boolean' || type === 'json' || type === 'date' ? type : 'string';
};

/** Valeurs initiales : le défaut déclaré (un booléen sans défaut part à `false`). */
export function inputInitialValues(inputs: readonly ContractWorkflowInput[]): FormValues {
  return Object.fromEntries(
    inputs.map((input) => [
      inputKey(input.name),
      typeOf(input) === 'boolean' && !(input.enum && input.enum.length > 0)
        ? input.default === 'true'
        : (input.default ?? ''),
    ]),
  );
}

const asText = (value: unknown): string =>
  typeof value === 'boolean' ? String(value) : typeof value === 'string' ? value.trim() : '';

/** Contrôle avant l'envoi : obligatoires, valeurs permises, type. Messages déjà traduits. */
export const inputsSchema = (t: TFunction, inputs: readonly ContractWorkflowInput[]) =>
  z.custom<FormValues>().superRefine((values, context) => {
    for (const input of inputs) {
      const key = inputKey(input.name);
      const value = asText(values[key]);
      if (value === '') {
        if (input.required && (input.default === undefined || input.default === ''))
          context.addIssue({ code: 'custom', path: [key], message: 'required' });
        continue;
      }
      if (input.enum && input.enum.length > 0 && !input.enum.includes(value))
        context.addIssue({ code: 'custom', path: [key], message: t('workflowEditor.launch.notAllowed') });
      else if (!matchesInputType(input.type, value))
        context.addIssue({
          code: 'custom',
          path: [key],
          message: t(`workflowEditor.launch.invalid.${typeOf(input)}`),
        });
    }
  });

/** Valeurs du formulaire → `WorkflowRun.parameters` (`nom=valeur`, vides omis). */
export function toRunParameters(inputs: readonly ContractWorkflowInput[], values: FormValues): string[] {
  return inputs.flatMap((input) => {
    const value = asText(values[inputKey(input.name)]);
    return value === '' ? [] : [`${input.name}=${value}`];
  });
}
