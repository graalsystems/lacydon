// SPDX-License-Identifier: Apache-2.0
import { ApiError, toJsonPatch, type JsonPatchOperation } from '@graal/api';
import { useMutation } from '@tanstack/react-query';
import { type ReactNode } from 'react';
import { useTranslation } from 'react-i18next';
import { toast } from 'sonner';
import type { ZodType } from 'zod';
import { Button } from '@/components/ui/button';
import { Spinner } from '@/components/ui/spinner';
import { classifyError, problemDescription } from './errors';
import { FormFields } from './form/form-fields';
import type { FieldSpec } from './form/field-spec';
import { useResourceForm, type FieldErrors, type FormValues } from './form/form-state';
import { usePermission, type ResourceRef } from './permissions';
import { ResourceState } from './resource-state';

/**
 * Pattern `ResourceForm` — création ET édition, avec la même description de champs.
 *
 * Création  : `onCreate(payload)`.
 * Édition   : `original` + `toPayload` → **JSON Patch RFC 6902** via `toJsonPatch`, puis
 *             `onPatch(operations)`. Règle 5 de `web/CLAUDE.md` : jamais de PUT complet. Un
 *             formulaire rouvert et réenvoyé sans modification n'émet AUCUNE requête.
 *
 * Erreurs de champ venues du serveur : le schéma `Error` du contrat
 * (`code`/`message`/`reason`/`hint`) **n'a pas de niveau champ**. Le pattern les accepte quand
 * même par `mapServerError`, et retombe sinon sur un bandeau d'erreur global avec `reason`.
 * Voir `CLAUDE.md` du dossier — c'est un manque du contrat, pas du pattern.
 */
export type ResourceFormProps = {
  schema: ZodType;
  fields: FieldSpec[];
  initialValues: FormValues;
  /** Valeurs du formulaire → forme du contrat. Sans lui, les valeurs sont envoyées telles quelles. */
  toPayload?: (values: FormValues) => unknown;
  submitLabel?: string;
  cancelLabel?: string;
  onCancel?: () => void;
  /** Droit requis pour ouvrir le formulaire. Refusé → état « sans droits », pas de champs. */
  permission?: { permission: string; resource: ResourceRef };
  /**
   * Traduit une erreur du serveur en erreurs de champ et, facultativement, en `message` (déjà
   * traduit) qui remplace la description du bandeau. Par défaut : convention `errors` du corps.
   */
  mapServerError?: (error: ApiError) => { fields?: FieldErrors; message?: string };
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
    children,
    footer,
    testId = 'resource-form',
  } = props;
  const { t } = useTranslation();
  const form = useResourceForm(schema, initialValues);
  const access = usePermission(permission?.permission, permission?.resource);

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
  // Le `message` traduit d'un `mapServerError` remplace la description générique du bandeau : un
  // refus nommé (droits manquants d'un kubeconfig…) mérite mieux que le texte anglais du contrat.
  const mappedMessage = failure instanceof ApiError ? mapServerError?.(failure).message : undefined;

  return (
    <form
      noValidate
      data-testid={testId}
      className="space-y-5"
      onSubmit={(event) => {
        event.preventDefault();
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
          <p className="font-medium">{t(`patterns.states.${failureKind}.title`)}</p>
          <p className="text-2xs opacity-90">
            {/* Refus de droit, base occupée : le texte traduit, jamais le `message` anglais du contrat. */}
            {mappedMessage ?? problemDescription(t, failureKind, failure)}
          </p>
        </div>
      )}

      <FormFields fields={fields} form={form} />
      {children}

      <div className="flex items-center gap-2 border-t pt-4">
        <Button type="submit" disabled={mutation.isPending} data-testid={`${testId}-submit`}>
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
        <div className="ml-auto">{footer}</div>
      </div>
    </form>
  );
}

/**
 * Convention par défaut, à défaut de contrat : un corps d'erreur qui porte `errors` (objet
 * `champ → message`, ou tableau `{ field, message }`) alimente les erreurs de champ.
 * Rien de tel dans le corps → aucune erreur de champ, seulement le bandeau global.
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
