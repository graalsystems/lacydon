// SPDX-License-Identifier: Apache-2.0
import { ApiError, toJsonPatch, type JsonPatchOperation } from '@graal/api';
import { useMutation } from '@tanstack/react-query';
import { type ReactNode } from 'react';
import { useTranslation } from 'react-i18next';
import { toast } from 'sonner';
import type { ZodType } from 'zod';
import { Button } from '@/components/ui/button';
import { Spinner } from '@/components/ui/spinner';
import { classifyError, problemDescription, problemTitle } from './errors';
import { FormFields } from './form/form-fields';
import type { FieldSpec } from './form/field-spec';
import { useResourceForm, type FieldErrors, type FormValues } from './form/form-state';
import { useRule, type PermissionRule } from './permissions';
import { ResourceState } from './resource-state';

/**
 * `ResourceForm` pattern — creation AND editing, with the same field description.
 *
 * Creation: `onCreate(payload)`.
 * Editing : `original` + `toPayload` → **RFC 6902 JSON Patch** through `toJsonPatch`, then
 *           `onPatch(operations)`. Rule 5 of `web/CLAUDE.md`: never a full PUT. A
 *           form reopened and resubmitted without change emits NO request.
 *
 * Field errors coming from the server: the contract `Error` schema
 * (`code`/`message`/`reason`/`hint`) **has no field level**. The pattern accepts them
 * anyway through `mapServerError`, and otherwise falls back to a global error banner with `reason`.
 * See the folder's `CLAUDE.md` — it is a gap of the contract, not of the pattern.
 */
export type ResourceFormProps = {
  schema: ZodType;
  fields: FieldSpec[];
  initialValues: FormValues;
  /** Form values → contract shape. Without it, the values are sent as is. */
  toPayload?: (values: FormValues) => unknown;
  submitLabel?: string;
  cancelLabel?: string;
  onCancel?: () => void;
  /** Permission required to open the form. Refused → "no permission" state, no fields. */
  permission?: PermissionRule;
  /**
   * Translates a server error into field errors and, optionally, into `message` (already
   * translated) that replaces the banner description. By default: the body `errors` convention.
   */
  mapServerError?: (error: ApiError) => { fields?: FieldErrors; message?: string };
  /**
   * Why what is entered can only be refused (a missing driver…), already translated: the button is
   * disabled and the reason written next to it.
   */
  blocked?: (values: FormValues) => string | undefined;
  children?: ReactNode;
  footer?: ReactNode;
  testId?: string;
} & (
  | {
      mode: 'create';
      onCreate: (payload: unknown) => Promise<unknown>;
      original?: undefined;
      onPatch?: undefined;
    }
  | {
      mode: 'edit';
      original: unknown;
      onPatch: (operations: JsonPatchOperation[]) => Promise<unknown>;
      onCreate?: undefined;
    }
);

export function ResourceForm(props: ResourceFormProps) {
  const {
    schema,
    fields,
    initialValues,
    toPayload,
    submitLabel,
    cancelLabel,
    onCancel,
    permission,
    mapServerError,
    blocked,
    children,
    footer,
    testId = 'resource-form',
  } = props;
  const { t } = useTranslation();
  const form = useResourceForm(schema, initialValues);
  const access = useRule(permission);

  const mutation = useMutation({
    mutationFn: async (values: FormValues) => {
      const payload = toPayload ? toPayload(values) : values;
      if (props.mode === 'edit') {
        const operations = toJsonPatch(props.original, payload);
        if (operations.length === 0) return { unchanged: true as const };
        await props.onPatch(operations);
        return { unchanged: false as const, operations };
      }
      await props.onCreate(payload);
      return { unchanged: false as const };
    },
    onSuccess: (result) => {
      if (result.unchanged) toast.info(t('patterns.form.noChange'));
    },
    onError: (error: unknown) => {
      if (!(error instanceof ApiError)) return;
      const mapped = mapServerError?.(error) ?? defaultServerErrors(error);
      if (mapped.fields && Object.keys(mapped.fields).length > 0) form.setFieldErrors(mapped.fields);
    },
  });

  if (permission && !access.allowed) {
    return <ResourceState kind={access.pending ? 'loading' : 'forbidden'} />;
  }

  const failure = mutation.error;
  const failureKind = failure ? classifyError(failure) : null;
  // The translated `message` of a `mapServerError` replaces the generic banner description: an
  // explicit refusal (missing permissions of a kubeconfig…) deserves better than the contract's English text.
  const mappedMessage = failure instanceof ApiError ? mapServerError?.(failure).message : undefined;

  const blockedReason = blocked?.(form.values);

  return (
    <form
      noValidate
      data-testid={testId}
      className="space-y-5"
      onSubmit={(event) => {
        event.preventDefault();
        if (blockedReason) return;
        const verdict = form.submit();
        if (!verdict.ok) return;
        mutation.mutate(verdict.values);
      }}
    >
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
          <p className="font-medium">{problemTitle(t, failureKind, failure)}</p>
          <p className="text-2xs opacity-90">
            {/* Permission refusal, busy database: the translated text, never the contract's English `message`. */}
            {mappedMessage ?? problemDescription(t, failureKind, failure)}
          </p>
        </div>
      )}

      <FormFields fields={fields} form={form} />
      {children}

      <div className="flex items-center gap-2 border-t pt-4">
        <Button
          type="submit"
          disabled={mutation.isPending || Boolean(blockedReason)}
          aria-describedby={blockedReason ? `${testId}-blocked` : undefined}
          data-testid={`${testId}-submit`}
        >
          {mutation.isPending && <Spinner />}
          {submitLabel ?? t(props.mode === 'edit' ? 'patterns.form.save' : 'patterns.form.create')}
        </Button>
        {onCancel && (
          <Button type="button" variant="ghost" onClick={onCancel}>
            {cancelLabel ?? t('patterns.form.cancel')}
          </Button>
        )}
        {props.mode === 'edit' && !form.isDirty && (
          <span className="text-2xs text-subtle-foreground">{t('patterns.form.noChange')}</span>
        )}
        {blockedReason && (
          <span id={`${testId}-blocked`} className="text-2xs text-warning-text" role="status">
            {blockedReason}
          </span>
        )}
        <div className="ml-auto">{footer}</div>
      </div>
    </form>
  );
}

/**
 * Default convention, failing a contract: an error body that carries `errors` (`field → message`
 * object, or `{ field, message }` array) feeds the field errors.
 * Nothing of the sort in the body → no field error, only the global banner.
 */
function defaultServerErrors(error: ApiError): { fields?: FieldErrors } {
  const body = error.body;
  if (typeof body !== 'object' || body === null || !('errors' in body)) return {};
  const raw = (body as { errors: unknown }).errors;
  const fields: FieldErrors = {};
  if (Array.isArray(raw)) {
    for (const item of raw) {
      if (typeof item !== 'object' || item === null) continue;
      const { field, message } = item as { field?: unknown; message?: unknown };
      if (typeof field === 'string' && typeof message === 'string') fields[field] = message;
    }
  } else if (typeof raw === 'object' && raw !== null) {
    for (const [field, message] of Object.entries(raw as Record<string, unknown>)) {
      if (typeof message === 'string') fields[field] = message;
    }
  }
  return { fields };
}
