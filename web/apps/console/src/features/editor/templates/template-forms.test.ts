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

const FILTER = TEMPLATES.find((item) => item.name === 'filter-parquet-s3')!;

describe('template form', () => {
  it('one field per declared parameter, typed; the graph name first', () => {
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

  it('prefilled with the template examples: the render passes as is', () => {
    const defaults = templateDefaults(FILTER.name, FILTER.parameters);
    expect(defaults['graphName']).toBe('filter-parquet-s3-1');
    expect(templateSchema(t, FILTER.parameters).safeParse(defaults).success).toBe(true);
    const values = toTemplateValues(FILTER.parameters, defaults);
    // `structure` goes back as an ARRAY, not a string: the backend rejects a mistyped value.
    expect(Array.isArray(values['structure'])).toBe(true);
    expect(Object.keys(values).sort()).toEqual(FILTER.parameters.map((p) => p.name).sort());
    expect('dag' in renderTemplate(FILTER, values)).toBe(true);
  });

  it('refuses unreadable JSON or of the wrong type, an empty field, an invalid graph name', () => {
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
    expect(issues({ graphName: 'Mon Graph' })).toEqual(['graphName:invalidName']);
  });

  it('any template name gives a valid graph name', () => {
    expect(suggestedGraphName('Average per group (S3)')).toBe('average-per-group-s3--1');
    expect(suggestedGraphName('___')).toBe('template-1');
  });
});

describe('verification report', () => {
  it('reads [schema per task, frameworks] and ignores what does not have that shape', () => {
    expect(
      parseVerifyReport([
        { read: [{ name: 'c', type: 'str' }, 'bruit'], empty: null },
        ['pandas', 1, 'pyspark'],
      ]),
    ).toEqual({
      schemas: { read: [{ name: 'c', type: 'str' }], empty: [] },
      frameworks: ['pandas', 'pyspark'],
    });
    expect(parseVerifyReport(null)).toEqual({ schemas: {}, frameworks: [] });
  });
});
