// SPDX-License-Identifier: Apache-2.0
import { describe, expect, it } from 'vitest';
import { renderTemplate, TEMPLATES } from '@/mocks/lowcode-db';
import { t } from '@/features/admin/shared/form-test-kit';
import { parseVerifyReport } from './template-api';
import {
  fieldName,
  suggestedGraphName,
  templateDefaults,
  templateFields,
  templateSchema,
  toTemplateValues,
} from './template-forms';

const FILTER = TEMPLATES.find((item) => item.name === 'filtrer-parquet-s3')!;

describe('formulaire d’un gabarit', () => {
  it('un champ par paramètre déclaré, typé ; le nom du graphe en tête', () => {
    const fields = templateFields(t, FILTER.parameters);
    expect(fields.map((field) => [field.name, field.kind])).toEqual([
      ['graphName', 'text'],
      ['p_bucket', 'text'],
      ['p_input_path', 'text'],
      ['p_structure', 'textarea'],
      ['p_column', 'text'],
      ['p_value', 'text'],
      ['p_output_path', 'text'],
    ]);
    const typed = templateFields(t, [
      { name: 'n', type: 'integer' },
      { name: 'x', type: 'number' },
      { name: 'b', type: 'boolean' },
      { name: 'o', type: 'object' },
    ]).slice(1);
    expect(typed.map((field) => field.kind)).toEqual(['number', 'number', 'switch', 'textarea']);
  });

  it('prérempli des exemples du gabarit : le rendu passe tel quel', () => {
    const defaults = templateDefaults(FILTER.name, FILTER.parameters);
    expect(defaults['graphName']).toBe('filtrer-parquet-s3-1');
    expect(templateSchema(t, FILTER.parameters).safeParse(defaults).success).toBe(true);
    const values = toTemplateValues(FILTER.parameters, defaults);
    // `structure` repart en TABLEAU, pas en chaîne : le backend refuse une valeur mal typée.
    expect(Array.isArray(values['structure'])).toBe(true);
    expect(Object.keys(values).sort()).toEqual(FILTER.parameters.map((p) => p.name).sort());
    expect('dag' in renderTemplate(FILTER, values)).toBe(true);
  });

  it('refuse un JSON illisible ou du mauvais type, un champ vide, un nom de graphe invalide', () => {
    const schema = templateSchema(t, FILTER.parameters);
    const defaults = templateDefaults(FILTER.name, FILTER.parameters);
    const issues = (patch: Record<string, unknown>) => {
      const result = schema.safeParse({ ...defaults, ...patch });
      return result.success
        ? []
        : result.error.issues.map((issue) => `${String(issue.path[0])}:${issue.message}`);
    };
    expect(issues({ [fieldName('structure')]: '[{' })).toEqual(['p_structure:gallery.form.errors.array']);
    expect(issues({ [fieldName('structure')]: '{"a": 1}' })).toEqual([
      'p_structure:gallery.form.errors.array',
    ]);
    expect(issues({ [fieldName('column')]: '  ' })).toEqual(['p_column:required']);
    expect(issues({ graphName: 'Mon Graphe' })).toEqual(['graphName:invalidName']);
  });

  it('un nom de gabarit quelconque donne un nom de graphe valide', () => {
    expect(suggestedGraphName('Moyenne par groupe (S3)')).toBe('moyenne-par-groupe-s3--1');
    expect(suggestedGraphName('___')).toBe('gabarit-1');
  });
});

describe('rapport de vérification', () => {
  it('lit [schéma par tâche, frameworks] et ignore ce qui n’en a pas la forme', () => {
    expect(
      parseVerifyReport([
        { lecture: [{ name: 'c', type: 'str' }, 'bruit'], vide: null },
        ['pandas', 1, 'pyspark'],
      ]),
    ).toEqual({
      schemas: { lecture: [{ name: 'c', type: 'str' }], vide: [] },
      frameworks: ['pandas', 'pyspark'],
    });
    expect(parseVerifyReport(null)).toEqual({ schemas: {}, frameworks: [] });
  });
});
