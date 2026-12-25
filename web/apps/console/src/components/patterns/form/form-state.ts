// SPDX-License-Identifier: Apache-2.0
/**
 * Minimal form state, shared by `ResourceForm` and `Wizard`.
 *
 * No react-hook-form: the console does not have this dependency and the lockfile is shared between
 * several worktrees. What is needed here fits in 100 lines — flat values, zod validation,
 * field errors (client AND server), "modified" state.
 *
 * **Values are flat.** `options.module` or `schedule.cron_expression` are NOT nested
 * keys: the form handles `module` and `cronExpression`, and it is the descriptor's `toPayload`
 * that rebuilds the contract shape. A single rule to remember, and readable zod
 * schemas.
 */
import { useCallback, useMemo, useRef, useState } from 'react';
import type { ZodType } from 'zod';

export type FormValues = Record<string, unknown>;
export type FieldErrors = Record<string, string>;

export type FormApi = {
  values: FormValues;
  errors: FieldErrors;
  /** Error displayable for a field: only after a `blur` or a submit attempt. */
  errorFor: (name: string) => string | undefined;
  setValue: (name: string, value: unknown) => void;
  blur: (name: string) => void;
  /** Validates against the given schema, shows what it refuses and returns the verdict. */
  submit: () => { ok: boolean; values: FormValues };
  setFieldErrors: (errors: FieldErrors) => void;
  reset: (values?: FormValues) => void;
  isDirty: boolean;
};

/**
 * Error messages: zod schemas emit **keys** (`required`, `invalidCron`…), never
 * a sentence. Translation happens at render time (`form-fields.tsx`) — this is what allows having
 * `fr`/`en` without duplicating the schemas.
 */
export function useResourceForm(schema: ZodType, initialValues: FormValues): FormApi {
  const [values, setValues] = useState<FormValues>(initialValues);
  // What was typed last, for the checks. A list sets its value and loses the focus in the same
  // gesture, before any render: `values` still holds the former value there, and the check would
  // call a choice that was just made missing.
  const latest = useRef<FormValues>(initialValues);
  // Comparison reference for `isDirty`, serialized: a `useRef` would be read during render.
  const [baseline, setBaseline] = useState(() => JSON.stringify(initialValues));
  const [clientErrors, setClientErrors] = useState<FieldErrors>({});
  const [serverErrors, setServerErrors] = useState<FieldErrors>({});
  const [touched, setTouched] = useState<Record<string, boolean>>({});

  const errors = useMemo(() => ({ ...clientErrors, ...serverErrors }), [clientErrors, serverErrors]);

  const setValue = useCallback((name: string, value: unknown) => {
    latest.current = { ...latest.current, [name]: value };
    setValues(latest.current);
    // An error (server OR client) on a field disappears as soon as the field is touched.
    // Two reasons: a server error that sticks after correction suggests nothing has
    // changed; and a client error that only clears on `blur` makes the layout jump
    // at the very moment the user presses the next button — the click is lost.
    setServerErrors((current) => (name in current ? omit(current, name) : current));
    setClientErrors((current) => (name in current ? omit(current, name) : current));
  }, []);

  const validate = useCallback(
    (candidate: FormValues) => {
      const result = schema.safeParse(candidate);
      if (result.success) return {};
      const collected: FieldErrors = {};
      for (const issue of result.error.issues) {
        const key = String(issue.path[0] ?? '_');
        collected[key] ??= issue.message;
      }
      return collected;
    },
    [schema],
  );

  const blur = useCallback(
    (name: string) => {
      setTouched((current) => ({ ...current, [name]: true }));
      setClientErrors(validate(latest.current));
    },
    [validate],
  );

  const submit = useCallback(() => {
    const found = validate(latest.current);
    // Shown on what was refused, not on what comes next: the fields of the following step of a wizard,
    // or those another choice brings, have not been tried yet.
    setTouched((current) => ({
      ...current,
      ...Object.fromEntries(Object.keys(found).map((name) => [name, true])),
    }));
    setClientErrors(found);
    return { ok: Object.keys(found).length === 0, values: latest.current };
  }, [validate]);

  const reset = useCallback(
    (next?: FormValues) => {
      const target = next ?? initialValues;
      setBaseline(JSON.stringify(target));
      latest.current = target;
      setValues(target);
      setClientErrors({});
      setServerErrors({});
      setTouched({});
    },
    [initialValues],
  );

  const errorFor = useCallback(
    (name: string) => (touched[name] || name in serverErrors ? errors[name] : undefined),
    [touched, serverErrors, errors],
  );

  const isDirty = useMemo(() => JSON.stringify(values) !== baseline, [values, baseline]);

  return {
    values,
    errors,
    errorFor,
    setValue,
    blur,
    submit,
    setFieldErrors: setServerErrors,
    reset,
    isDirty,
  };
}

function omit(source: FieldErrors, key: string): FieldErrors {
  const copy = { ...source };
  delete copy[key];
  return copy;
}
