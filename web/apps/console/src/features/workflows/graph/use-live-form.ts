// SPDX-License-Identifier: Apache-2.0
import { useMemo, useState } from 'react';
import type { FieldErrors, FormApi, FormValues } from '@/components/patterns';

/**
 * Un `FormApi` pour `FormFields` sans envoi : chaque saisie est remontée aussitôt (`onChange`), et les
 * erreurs viennent de la validation de l'éditeur. Les valeurs de saisie restent locales (une ligne vide
 * d'une liste, une paire `clé=` en cours), la définition ne reçoit que leur forme du contrat. Le panneau
 * est remonté (`key`) quand l'étape change de l'extérieur — onglet JSON, autre étape.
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
