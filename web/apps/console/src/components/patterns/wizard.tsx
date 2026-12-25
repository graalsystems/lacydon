// SPDX-License-Identifier: Apache-2.0
import { ApiError } from '@graal/api';
import { useMutation } from '@tanstack/react-query';
import { CheckIcon, ChevronLeftIcon, ChevronRightIcon } from 'lucide-react';
import { useState, type ReactNode } from 'react';
import { useTranslation } from 'react-i18next';
import type { ZodType } from 'zod';
import { Button } from '@/components/ui/button';
import { Spinner } from '@/components/ui/spinner';
import { cn } from '@/lib/utils';
import { classifyError, problemDescription, problemTitle } from './errors';
import { FormFields } from './form/form-fields';
import type { FieldSpec } from './form/field-spec';
import { useResourceForm, type FieldErrors, type FormApi, type FormValues } from './form/form-state';
import { usePermission, type ResourceRef } from './permissions';
import { ResourceState } from './resource-state';

/**
 * `Wizard` pattern — several steps, validation per step, going back **without loss**.
 *
 * A single values object for all steps: going back cannot erase what was
 * typed, because there is nothing to remount. "Next" validates the schema of the current step
 * and only it; "Finish" revalidates all steps and brings the user back to the first
 * one that does not pass (with its errors), instead of failing wholesale on the last.
 */
export type WizardStep = {
  id: string;
  /** Already translated. */
  label: string;
  description?: string;
  /** Schema of THIS step (the fields of other steps are not validated here). */
  schema: ZodType;
  fields?: FieldSpec[];
  /** Free content (choice of a type, summary…), in addition to or instead of the fields. */
  render?: (form: FormApi) => ReactNode;
};

export function Wizard({
  steps,
  initialValues,
  onSubmit,
  submitLabel,
  onCancel,
  permission,
  mapServerError,
  testId = 'wizard',
}: {
  steps: WizardStep[];
  initialValues: FormValues;
  onSubmit: (values: FormValues) => Promise<unknown>;
  submitLabel?: string;
  onCancel?: () => void;
  permission?: { permission: string; resource: ResourceRef };
  mapServerError?: (error: ApiError) => { fields?: FieldErrors };
  testId?: string;
}) {
  const { t } = useTranslation();
  const [index, setIndex] = useState(0);
  const step = steps[index];
  const form = useResourceForm(step?.schema ?? EMPTY_SCHEMA, initialValues);
  const access = usePermission(permission?.permission, permission?.resource);

  const mutation = useMutation({
    mutationFn: (values: FormValues) => onSubmit(values),
    onError: (error: unknown) => {
      if (!(error instanceof ApiError)) return;
      const fields = mapServerError?.(error)?.fields;
      if (fields && Object.keys(fields).length > 0) form.setFieldErrors(fields);
    },
  });

  if (permission && !access.allowed) return <ResourceState kind={access.pending ? 'loading' : 'forbidden'} />;
  if (!step) return null;

  const isLast = index === steps.length - 1;

  const goNext = () => {
    if (!form.submit().ok) return;
    setIndex((current) => Math.min(current + 1, steps.length - 1));
  };

  const finish = () => {
    if (!form.submit().ok) return;
    // Full revalidation: a previous step may have been emptied afterwards.
    for (const [position, candidate] of steps.entries()) {
      const result = candidate.schema.safeParse(form.values);
      if (result.success) continue;
      const collected: FieldErrors = {};
      for (const issue of result.error.issues) collected[String(issue.path[0] ?? '_')] ??= issue.message;
      form.setFieldErrors(collected);
      setIndex(position);
      return;
    }
    mutation.mutate(form.values);
  };

  const failureKind = mutation.error ? classifyError(mutation.error) : null;

  return (
    <div className="space-y-5" data-testid={testId} data-step={step.id}>
      <ol className="flex flex-wrap items-center gap-1.5" aria-label={t('patterns.wizard.steps')}>
        {steps.map((item, position) => (
          <li key={item.id} className="flex items-center gap-1.5">
            <span
              className={cn(
                'inline-flex h-7 items-center gap-1.5 rounded-lg px-2.5 text-control',
                position === index && 'bg-surface-2 font-medium text-foreground',
                position < index && 'text-success-text',
                position > index && 'text-subtle-foreground',
              )}
              {...(position === index ? { 'aria-current': 'step' as const } : {})}
            >
              {position < index ? (
                <CheckIcon className="size-3.5" aria-hidden />
              ) : (
                <span className="font-mono text-2xs tabular-nums">{position + 1}</span>
              )}
              {item.label}
            </span>
            {position < steps.length - 1 && (
              <ChevronRightIcon className="size-3 text-subtle-foreground" aria-hidden />
            )}
          </li>
        ))}
      </ol>

      {step.description && <p className="text-control text-muted-foreground">{step.description}</p>}

      {failureKind && (
        <div
          role="alert"
          data-testid={`${testId}-error`}
          data-kind={failureKind}
          className={
            failureKind === 'unavailable'
              ? 'rounded-lg border bg-surface-2 px-3 py-2 text-control text-muted-foreground'
              : failureKind === 'busy'
                ? 'rounded-lg border border-warning/30 bg-warning-subtle px-3 py-2 text-control text-warning-text'
                : 'rounded-lg border border-danger/30 bg-danger-subtle px-3 py-2 text-control text-danger-text'
          }
        >
          <p className="font-medium">{problemTitle(t, failureKind, mutation.error)}</p>
          <p className="text-2xs opacity-90">
            {/* Permission refusal, busy database: the translated text, never the contract's English `message`. */}
            {problemDescription(t, failureKind, mutation.error)}
          </p>
        </div>
      )}

      {step.fields && step.fields.length > 0 && <FormFields fields={step.fields} form={form} />}
      {step.render?.(form)}

      <div className="flex items-center gap-2 border-t pt-4">
        <Button
          type="button"
          variant="outline"
          disabled={index === 0}
          onClick={() => setIndex((current) => Math.max(0, current - 1))}
          data-testid={`${testId}-previous`}
        >
          <ChevronLeftIcon />
          {t('patterns.wizard.previous')}
        </Button>
        {isLast ? (
          <Button
            type="button"
            onClick={finish}
            disabled={mutation.isPending}
            data-testid={`${testId}-finish`}
          >
            {mutation.isPending && <Spinner />}
            {submitLabel ?? t('patterns.wizard.finish')}
          </Button>
        ) : (
          <Button type="button" onClick={goNext} data-testid={`${testId}-next`}>
            {t('patterns.wizard.next')}
            <ChevronRightIcon />
          </Button>
        )}
        {onCancel && (
          <Button type="button" variant="ghost" onClick={onCancel}>
            {t('patterns.form.cancel')}
          </Button>
        )}
        <span className="ml-auto text-2xs text-subtle-foreground tabular-nums">
          {t('patterns.wizard.position', { current: index + 1, total: steps.length })}
        </span>
      </div>
    </div>
  );
}

const EMPTY_SCHEMA = { safeParse: () => ({ success: true as const, data: {} }) } as unknown as ZodType;
