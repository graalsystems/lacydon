// SPDX-License-Identifier: Apache-2.0
import { useMemo, useState } from 'react';
import type { FieldErrors, FormApi, FormValues } from '@/components/patterns';

/**
 * A `FormApi` for `FormFields` without submission: each input is propagated at once (`onChange`), and the
 * errors come from the editor's validation. Input values stay local (an empty row
 * of a list, a `key=` pair in progress), the definition receives only their contract shape. The panel
 * is remounted (`key`) when the step changes from outside — JSON tab, another step.
 */
export function useLiveForm(
  initial: FormValues,
  onChange: (name: string, value: unknown, values: FormValues) => void,
  errors: FieldErrors,
): FormApi {
  const [values, setValues] = useState<FormValues>(initial);
  return useMemo<FormApi>(
    () => ({
      values,
      errors,
      errorFor: (name) => errors[name],
      setValue: (name, value) => {
        const next = { ...values, [name]: value };
        setValues(next);
        onChange(name, value, next);
      },
      blur: () => {},
      submit: () => ({ ok: Object.keys(errors).length === 0, values }),
      setFieldErrors: () => {},
      reset: (next) => setValues(next ?? initial),
      isDirty: false,
    }),
    [values, errors, initial, onChange],
  );
}
