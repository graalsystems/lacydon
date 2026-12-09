// SPDX-License-Identifier: Apache-2.0
/**
 * État de formulaire minimal, partagé par `ResourceForm` et `Wizard`.
 *
 * Pas de react-hook-form : la console n'a pas cette dépendance et le lockfile est partagé entre
 * plusieurs worktrees. Ce qu'il faut ici tient en 100 lignes — valeurs plates, validation zod,
 * erreurs de champ (client ET serveur), état « modifié ».
 *
 * **Les valeurs sont plates.** `options.module` ou `schedule.cron_expression` ne sont PAS des clés
 * imbriquées : le formulaire manipule `module` et `cronExpression`, et c'est `toPayload` du
 * descripteur qui reconstruit la forme du contrat. Une seule règle à retenir, et des schémas zod
 * lisibles.
 */
import { useCallback, useMemo, useState } from 'react';
import type { ZodType } from 'zod';

export type FormValues = Record<string, unknown>;
export type FieldErrors = Record<string, string>;

export type FormApi = {
  values: FormValues;
  errors: FieldErrors;
  /** Erreur affichable pour un champ : seulement après un `blur` ou une tentative d'envoi. */
  errorFor: (name: string) => string | undefined;
  setValue: (name: string, value: unknown) => void;
  blur: (name: string) => void;
  /** Valide contre le schéma fourni ; marque tout comme « tenté » et renvoie le verdict. */
  submit: () => { ok: boolean; values: FormValues };
  setFieldErrors: (errors: FieldErrors) => void;
  reset: (values?: FormValues) => void;
  isDirty: boolean;
};

/**
 * Messages d'erreur : les schémas zod émettent des **clés** (`required`, `invalidCron`…), jamais
 * une phrase. La traduction se fait au rendu (`form-fields.tsx`) — c'est ce qui permet d'avoir
 * `fr`/`en` sans dupliquer les schémas.
 */
export function useResourceForm(schema: ZodType, initialValues: FormValues): FormApi {
  const [values, setValues] = useState<FormValues>(initialValues);
  // Référence de comparaison pour `isDirty`, sérialisée : un `useRef` serait lu pendant le rendu.
  const [baseline, setBaseline] = useState(() => JSON.stringify(initialValues));
  const [clientErrors, setClientErrors] = useState<FieldErrors>({});
  const [serverErrors, setServerErrors] = useState<FieldErrors>({});
  const [touched, setTouched] = useState<Record<string, boolean>>({});
  const [attempted, setAttempted] = useState(false);

  const errors = useMemo(() => ({ ...clientErrors, ...serverErrors }), [clientErrors, serverErrors]);

  const setValue = useCallback((name: string, value: unknown) => {
    setValues((current) => ({ ...current, [name]: value }));
    // Une erreur (serveur OU client) sur un champ disparaît dès qu'on touche ce champ.
    // Deux raisons : une erreur serveur qui colle après correction fait croire que rien n'a
    // changé ; et une erreur client qui ne s'efface qu'au `blur` fait sauter la mise en page
    // au moment précis où l'utilisateur appuie sur le bouton suivant — le clic se perd.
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
      setClientErrors(validate(values));
    },
    [validate, values],
  );

  const submit = useCallback(() => {
    setAttempted(true);
    const found = validate(values);
    setClientErrors(found);
    return { ok: Object.keys(found).length === 0, values };
  }, [validate, values]);

  const reset = useCallback(
    (next?: FormValues) => {
      const target = next ?? initialValues;
      setBaseline(JSON.stringify(target));
      setValues(target);
      setClientErrors({});
      setServerErrors({});
      setTouched({});
      setAttempted(false);
    },
    [initialValues],
  );

  const errorFor = useCallback(
    (name: string) => (attempted || touched[name] || name in serverErrors ? errors[name] : undefined),
    [attempted, touched, serverErrors, errors],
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
