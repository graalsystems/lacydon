// SPDX-License-Identifier: Apache-2.0
/**
 * The references the editor offers to insert into a template field (ADR 0102 §1). They are code,
 * not interface text: they do not go through i18n (i18next would interpret the braces).
 */
export const stepOutputsReference = (step: string) =>
  /^[A-Za-z0-9_]+$/u.test(step) ? `{{ steps.${step}.outputs }}` : `{{ steps["${step}"].outputs }}`;
export const stepStatusReference = (step: string) =>
  /^[A-Za-z0-9_]+$/u.test(step) ? `{{ steps.${step}.status }}` : `{{ steps["${step}"].status }}`;
export const paramReference = (name: string) => `{{ params.${name} }}`;

export const ITEM_REFERENCES = ['{{ item }}', '{{ item_index }}'] as const;
export const RUN_REFERENCES = [
  '{{ run.id }}',
  '{{ run.logical_date }}',
  '{{ workflow.name }}',
  '{{ attempt }}',
] as const;
export const TEMPLATE_EXAMPLE = '{{ steps.extract.outputs.files | json }}';
export const FOR_EACH_EXAMPLE = '{{ steps.list.outputs.body.regions }}';
