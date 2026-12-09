// SPDX-License-Identifier: Apache-2.0
import { FileUpIcon, PlusIcon, XIcon } from 'lucide-react';
import { useRef, useState } from 'react';
import { useTranslation } from 'react-i18next';
import { Button } from '@/components/ui/button';
import { Input } from '@/components/ui/input';
import { Label } from '@/components/ui/label';
import { Select, SelectContent, SelectItem, SelectTrigger, SelectValue } from '@/components/ui/select';
import { Switch } from '@/components/ui/switch';
import { Textarea } from '@/components/ui/textarea';
import { cn } from '@/lib/utils';
import { validateCron } from './cron';
import { TEXTFILE_MAX_BYTES, visibleFields, type FieldSpec } from './field-spec';
import type { FormApi } from './form-state';

/**
 * Rendu des champs décrits par `FieldSpec[]`. Un seul endroit sait à quoi ressemble un label, une
 * erreur de champ, une paire clé/valeur ou un champ cron — donc un seul endroit à corriger.
 */
const ERROR_KEYS = {
  required: 'patterns.form.errors.required',
  invalid: 'patterns.form.errors.invalid',
  invalidName: 'patterns.form.errors.invalidName',
  invalidCron: 'patterns.form.errors.invalidCron',
  tooLong: 'patterns.form.errors.tooLong',
  positive: 'patterns.form.errors.positive',
  fileTooLarge: 'patterns.form.errors.fileTooLarge',
  fileUnreadable: 'patterns.form.errors.fileUnreadable',
  invalidLabels: 'patterns.form.labels.invalid',
} as const;

const CRON_FIELD_KEYS = {
  second: 'patterns.form.cron.fields.second',
  minute: 'patterns.form.cron.fields.minute',
  hour: 'patterns.form.cron.fields.hour',
  dayOfMonth: 'patterns.form.cron.fields.dayOfMonth',
  month: 'patterns.form.cron.fields.month',
  dayOfWeek: 'patterns.form.cron.fields.dayOfWeek',
} as const;

/** Message précis d'un cron invalide : quel champ, et pourquoi. `undefined` si l'expression tient. */
function useCronMessage(): (value: unknown) => string | undefined {
  const { t } = useTranslation();
  return (value) => {
    if (typeof value !== 'string' || value.trim() === '') return undefined;
    const problem = validateCron(value);
    if (!problem) return undefined;
    if (problem.reason === 'count') return t('patterns.form.cron.count');
    return t('patterns.form.cron.field', {
      field: t(CRON_FIELD_KEYS[problem.field as keyof typeof CRON_FIELD_KEYS]),
      reason: t(problem.reason === 'range' ? 'patterns.form.cron.range' : 'patterns.form.cron.syntax'),
    });
  };
}

/** Traduit une clé d'erreur émise par un schéma zod ; laisse passer tel quel un message serveur. */
function useFieldErrorText(): (message: string | undefined) => string | undefined {
  const { t } = useTranslation();
  return (message) => {
    if (!message) return undefined;
    const key = ERROR_KEYS[message as keyof typeof ERROR_KEYS];
    return key ? t(key) : message;
  };
}

export function FormFields({ fields, form }: { fields: FieldSpec[]; form: FormApi }) {
  return (
    <div className="grid gap-4 sm:grid-cols-2">
      {visibleFields(fields, form.values).map((field) => (
        <FormField key={field.name} field={field} form={form} />
      ))}
    </div>
  );
}

function FormField({ field, form }: { field: FieldSpec; form: FormApi }) {
  const { t } = useTranslation();
  const translate = useFieldErrorText();
  const cronMessage = useCronMessage();
  // Pour un champ cron, on remplace le message générique (« expression invalide ») par la raison
  // précise : le champ fautif et pourquoi. Un seul message affiché, le plus utile.
  const error =
    field.kind === 'cron'
      ? (cronMessage(form.values[field.name]) ?? translate(form.errorFor(field.name)))
      : translate(form.errorFor(field.name));
  const id = `field-${field.name}`;
  const describedBy = error ? `${id}-error` : field.description ? `${id}-help` : undefined;

  return (
    <div className={cn('space-y-1.5', (field.wide || WIDE_KINDS.has(field.kind)) && 'sm:col-span-2')}>
      <Label htmlFor={id} className="text-control">
        {field.label}
        {field.required && (
          <span className="text-danger-text" aria-hidden>
            *
          </span>
        )}
        {!field.required && (
          <span className="text-2xs font-normal text-subtle-foreground">{t('patterns.form.optional')}</span>
        )}
      </Label>

      <Control field={field} form={form} id={id} invalid={Boolean(error)} describedBy={describedBy} />

      {field.description && !error && (
        <p id={`${id}-help`} className="text-2xs text-muted-foreground">
          {field.description}
        </p>
      )}
      {error && (
        <p id={`${id}-error`} className="text-2xs text-danger-text" role="alert">
          {error}
        </p>
      )}
    </div>
  );
}

const WIDE_KINDS = new Set(['textarea', 'script', 'keyvalue', 'list', 'cron', 'textfile', 'rows']);

function Control({
  field,
  form,
  id,
  invalid,
  describedBy,
}: {
  field: FieldSpec;
  form: FormApi;
  id: string;
  invalid: boolean;
  describedBy: string | undefined;
}) {
  const { t } = useTranslation();
  const value = form.values[field.name];
  const common = {
    id,
    'aria-invalid': invalid || undefined,
    ...(describedBy ? { 'aria-describedby': describedBy } : {}),
    onBlur: () => form.blur(field.name),
  };

  switch (field.kind) {
    case 'textarea':
      return (
        <Textarea
          {...common}
          rows={field.rows ?? 4}
          value={asString(value)}
          {...(field.placeholder ? { placeholder: field.placeholder } : {})}
          onChange={(event) => form.setValue(field.name, event.target.value)}
        />
      );

    case 'script':
      return (
        <Textarea
          {...common}
          rows={field.rows ?? 8}
          className="font-mono text-xs"
          value={asLines(value).join('\n')}
          {...(field.placeholder ? { placeholder: field.placeholder } : {})}
          onChange={(event) => form.setValue(field.name, event.target.value.split('\n'))}
        />
      );

    case 'number':
      return (
        <Input
          {...common}
          type="number"
          inputMode="numeric"
          value={value === undefined || value === null ? '' : String(value)}
          {...(field.min === undefined ? {} : { min: field.min })}
          {...(field.max === undefined ? {} : { max: field.max })}
          onChange={(event) =>
            form.setValue(field.name, event.target.value === '' ? undefined : Number(event.target.value))
          }
        />
      );

    case 'select':
      return (
        <Select
          value={asString(value)}
          onValueChange={(next) => {
            form.setValue(field.name, next);
            form.blur(field.name);
          }}
        >
          <SelectTrigger id={id} aria-invalid={invalid || undefined} className="w-full">
            <SelectValue placeholder={field.placeholder ?? t('patterns.form.choose')} />
          </SelectTrigger>
          <SelectContent>
            {(field.options ?? []).map((option) => (
              <SelectItem key={option.value} value={option.value}>
                {option.label}
              </SelectItem>
            ))}
          </SelectContent>
        </Select>
      );

    case 'switch':
      return (
        <div className="flex h-8 items-center">
          <Switch
            id={id}
            checked={value === true}
            onCheckedChange={(next) => form.setValue(field.name, next)}
          />
        </div>
      );

    case 'keyvalue':
      return <KeyValueControl field={field} form={form} />;

    case 'list':
      return <ListControl field={field} form={form} />;

    case 'rows':
      return <RowsControl field={field} form={form} id={id} describedBy={describedBy} />;

    case 'cron':
      return <CronControl field={field} form={form} id={id} invalid={invalid} />;

    case 'textfile':
      return <TextFileControl field={field} form={form} common={common} />;

    case 'secret':
      // Masqué, et jamais proposé à la saisie automatique : `new-password` empêche le navigateur de
      // remplir le champ avec le mot de passe de session de l'utilisateur.
      return (
        <Input
          {...common}
          type="password"
          autoComplete="new-password"
          spellCheck={false}
          className="font-mono"
          value={asString(value)}
          {...(field.placeholder ? { placeholder: field.placeholder } : {})}
          onChange={(event) => form.setValue(field.name, event.target.value)}
        />
      );

    default:
      return (
        <Input
          {...common}
          value={asString(value)}
          {...(field.placeholder ? { placeholder: field.placeholder } : {})}
          onChange={(event) => form.setValue(field.name, event.target.value)}
        />
      );
  }
}

/**
 * Texte en chasse fixe + import d'un fichier lu par le navigateur (`File.text()`). Le contenu ne va
 * que dans l'état du formulaire : ni journal, ni stockage. Correcteur et saisie automatique coupés —
 * un kubeconfig porte des identifiants.
 */
function TextFileControl({
  field,
  form,
  common,
}: {
  field: FieldSpec;
  form: FormApi;
  common: {
    id: string;
    'aria-invalid': true | undefined;
    'aria-describedby'?: string;
    onBlur: () => void;
  };
}) {
  const { t } = useTranslation();
  const picker = useRef<HTMLInputElement>(null);
  return (
    <div className="space-y-2">
      <Textarea
        {...common}
        rows={field.rows ?? 10}
        spellCheck={false}
        autoComplete="off"
        autoCapitalize="off"
        className="font-mono text-xs"
        value={asString(form.values[field.name])}
        {...(field.placeholder ? { placeholder: field.placeholder } : {})}
        onChange={(event) => form.setValue(field.name, event.target.value)}
      />
      <input
        ref={picker}
        type="file"
        className="sr-only"
        tabIndex={-1}
        aria-hidden
        {...(field.accept ? { accept: field.accept } : {})}
        data-testid={`${common.id}-file`}
        onChange={async (event) => {
          const input = event.currentTarget;
          const file = input.files?.[0];
          // Réarmé tout de suite : réimporter le même fichier doit redéclencher `change`.
          input.value = '';
          if (!file) return;
          if (file.size > TEXTFILE_MAX_BYTES) {
            form.setFieldErrors({ [field.name]: 'fileTooLarge' });
            return;
          }
          try {
            form.setValue(field.name, await file.text());
          } catch {
            form.setFieldErrors({ [field.name]: 'fileUnreadable' });
          }
        }}
      />
      <Button
        type="button"
        variant="outline"
        size="xs"
        onClick={() => picker.current?.click()}
        data-testid={`${common.id}-import`}
      >
        <FileUpIcon aria-hidden />
        {t('patterns.form.importFile')}
      </Button>
    </div>
  );
}

function CronControl({
  field,
  form,
  id,
  invalid,
}: {
  field: FieldSpec;
  form: FormApi;
  id: string;
  invalid: boolean;
}) {
  const { t } = useTranslation();
  const value = asString(form.values[field.name]);

  return (
    <div className="space-y-2">
      <Input
        id={id}
        value={value}
        className="font-mono"
        aria-invalid={invalid || undefined}
        placeholder={field.placeholder ?? '0 6 * * *'}
        onChange={(event) => form.setValue(field.name, event.target.value)}
        onBlur={() => form.blur(field.name)}
      />
      <div className="flex flex-wrap items-center gap-1.5">
        {CRON_PRESETS.map((preset) => (
          <Button
            key={preset.expression}
            type="button"
            variant="outline"
            size="xs"
            onClick={() => {
              form.setValue(field.name, preset.expression);
              form.blur(field.name);
            }}
          >
            {t(preset.labelKey)}
          </Button>
        ))}
      </div>
    </div>
  );
}

const CRON_PRESETS = [
  { expression: '0 6 * * *', labelKey: 'patterns.form.cron.presets.dailySix' },
  { expression: '0 * * * *', labelKey: 'patterns.form.cron.presets.hourly' },
  { expression: '0 6 * * 1', labelKey: 'patterns.form.cron.presets.weekly' },
] as const;

/**
 * Paires clé/valeur (labels, variables d'environnement, `--conf`). La valeur du formulaire reste un
 * `Record<string, string>` ; les LIGNES vivent ici, pour qu'une paire en cours de saisie (clé vide,
 * clé en double) reste affichée : « Ajouter une entrée » n'ajoutait rien quand la ligne vide était
 * filtrée du `Record` aussitôt poussée. Une ligne à clé vide n'est jamais émise ; une clé répétée
 * garde la dernière valeur. Si le `Record` change hors d'ici (réinitialisation après enregistrement),
 * les lignes repartent de lui.
 */
function KeyValueControl({ field, form }: { field: FieldSpec; form: FormApi }) {
  const { t } = useTranslation();
  const record = asRecord(form.values[field.name]);
  const [rows, setRows] = useState<[string, string][]>(() => Object.entries(record));
  if (!sameRecord(pairsToRecord(rows), record)) setRows(Object.entries(record));

  const update = (next: [string, string][]) => {
    setRows(next);
    form.setValue(field.name, pairsToRecord(next));
  };
  const edit = (index: number, pair: [string, string]) =>
    update(rows.map((row, position) => (position === index ? pair : row)));

  return (
    <div className="space-y-2" data-testid={`keyvalue-${field.name}`}>
      {rows.map(([key, value], index) => (
        <div key={index} className="flex items-center gap-2">
          <Input
            value={key}
            aria-label={t('patterns.form.pairKey')}
            className="h-7 w-40 font-mono text-xs"
            onChange={(event) => edit(index, [event.target.value, value])}
            onBlur={() => form.blur(field.name)}
          />
          <Input
            value={value}
            aria-label={t('patterns.form.pairValue')}
            className="h-7 flex-1 font-mono text-xs"
            onChange={(event) => edit(index, [key, event.target.value])}
            onBlur={() => form.blur(field.name)}
          />
          <Button
            type="button"
            variant="ghost"
            size="icon-xs"
            aria-label={t('patterns.form.removePair')}
            onClick={() => update(rows.filter((_, position) => position !== index))}
          >
            <XIcon />
          </Button>
        </div>
      ))}
      <Button type="button" variant="outline" size="xs" onClick={() => update([...rows, ['', '']])}>
        <PlusIcon />
        {t('patterns.form.addPair')}
      </Button>
    </div>
  );
}

const pairsToRecord = (pairs: [string, string][]): Record<string, string> =>
  Object.fromEntries(pairs.map(([key, value]) => [key.trim(), value] as const).filter(([key]) => key !== ''));

const sameRecord = (left: Record<string, string>, right: Record<string, string>) => {
  const keys = Object.keys(left);
  return keys.length === Object.keys(right).length && keys.every((key) => right[key] === left[key]);
};

/**
 * Liste de valeurs. Avec `options`, chaque entrée se CHOISIT (les bibliothèques d'un job : un nom de
 * fichier affiché, une clé envoyée) ; une valeur absente des options reste affichée telle quelle, pour
 * ne rien perdre d'un job créé ailleurs.
 */
function ListControl({ field, form }: { field: FieldSpec; form: FormApi }) {
  const { t } = useTranslation();
  const items = asLines(form.values[field.name]);
  const options = field.options ?? [];
  const setItem = (index: number, value: string) => {
    const next = [...items];
    next[index] = value;
    form.setValue(field.name, next);
  };

  return (
    <div className="space-y-2">
      {items.map((item, index) => (
        <div key={index} className="flex items-center gap-2">
          {options.length > 0 ? (
            <Select value={item} onValueChange={(next) => setItem(index, next)}>
              <SelectTrigger aria-label={field.label} className="h-7 flex-1 text-xs">
                <SelectValue placeholder={t('patterns.form.choose')} />
              </SelectTrigger>
              <SelectContent>
                {(options.some((option) => option.value === item) || item === ''
                  ? options
                  : [{ value: item, label: item }, ...options]
                ).map((option) => (
                  <SelectItem key={option.value} value={option.value}>
                    {option.label}
                  </SelectItem>
                ))}
              </SelectContent>
            </Select>
          ) : (
            <Input
              value={item}
              aria-label={field.label}
              className="h-7 flex-1 font-mono text-xs"
              onChange={(event) => setItem(index, event.target.value)}
            />
          )}
          <Button
            type="button"
            variant="ghost"
            size="icon-xs"
            aria-label={t('patterns.form.removeItem')}
            onClick={() =>
              form.setValue(
                field.name,
                items.filter((_, position) => position !== index),
              )
            }
          >
            <XIcon />
          </Button>
        </div>
      ))}
      <Button
        type="button"
        variant="outline"
        size="xs"
        onClick={() => form.setValue(field.name, [...items, ''])}
      >
        <PlusIcon />
        {t('patterns.form.addItem')}
      </Button>
    </div>
  );
}

/**
 * Lignes à colonnes fixes (`rows`) : une grille de contrôles, une ligne par entrée, chaque cellule
 * nommée « <colonne>, ligne <n> » pour un lecteur d'écran. La valeur du formulaire est la liste des
 * lignes telles quelles (`Record<string, string>[]`) ; `max` borne l'ajout. Un choix dont la valeur en
 * place est absente des options la garde (une connexion retirée du catalogue ne disparaît pas à l'envoi).
 */
function RowsControl({
  field,
  form,
  id,
  describedBy,
}: {
  field: FieldSpec;
  form: FormApi;
  id: string;
  describedBy: string | undefined;
}) {
  const { t } = useTranslation();
  const rows = asRows(form.values[field.name]);
  const columns = field.columns ?? [];
  const full = field.max !== undefined && rows.length >= field.max;
  const edit = (index: number, column: string, value: string) =>
    form.setValue(
      field.name,
      rows.map((row, position) => (position === index ? { ...row, [column]: value } : row)),
    );
  const blank = (): Record<string, string> =>
    Object.fromEntries(columns.map((column) => [column.name, column.initial ?? '']));

  return (
    <div
      id={id}
      role="group"
      aria-label={field.label}
      {...(describedBy ? { 'aria-describedby': describedBy } : {})}
      className="space-y-2"
      data-testid={`rows-${field.name}`}
    >
      {rows.map((row, index) => (
        <div
          key={index}
          className="flex flex-wrap items-center gap-2"
          data-testid={`rows-${field.name}-${index}`}
        >
          {columns.map((column) => {
            const label = t('patterns.form.rowCell', { column: column.label, row: index + 1 });
            const cellId = `${id}.${index}.${column.name}`;
            const value = row[column.name] ?? '';
            if (column.kind === 'select') {
              const options = column.options ?? [];
              const listed =
                value === '' || options.some((option) => option.value === value)
                  ? options
                  : [{ value, label: value }, ...options];
              return (
                <Select
                  key={column.name}
                  value={value}
                  onValueChange={(next) => {
                    edit(index, column.name, next);
                    form.blur(field.name);
                  }}
                >
                  <SelectTrigger
                    id={cellId}
                    aria-label={label}
                    className={cn('h-7 min-w-36 flex-1 text-xs', column.mono && 'font-mono')}
                  >
                    <SelectValue placeholder={column.placeholder ?? t('patterns.form.choose')} />
                  </SelectTrigger>
                  <SelectContent>
                    {listed.map((option) => (
                      <SelectItem key={option.value} value={option.value}>
                        {option.label}
                      </SelectItem>
                    ))}
                  </SelectContent>
                </Select>
              );
            }
            return (
              <Input
                key={column.name}
                id={cellId}
                value={value}
                aria-label={label}
                spellCheck={false}
                autoComplete="off"
                className={cn('h-7 min-w-44 flex-1 text-xs', column.mono && 'font-mono')}
                {...(column.placeholder ? { placeholder: column.placeholder } : {})}
                onChange={(event) => edit(index, column.name, event.target.value)}
                onBlur={() => form.blur(field.name)}
              />
            );
          })}
          <Button
            type="button"
            variant="ghost"
            size="icon-xs"
            aria-label={t('patterns.form.removeRow', { row: index + 1 })}
            data-testid={`rows-${field.name}-${index}-remove`}
            onClick={() =>
              form.setValue(
                field.name,
                rows.filter((_, position) => position !== index),
              )
            }
          >
            <XIcon />
          </Button>
        </div>
      ))}
      <Button
        type="button"
        variant="outline"
        size="xs"
        disabled={full}
        data-testid={`rows-${field.name}-add`}
        onClick={() => form.setValue(field.name, [...rows, blank()])}
      >
        <PlusIcon />
        {t('patterns.form.addRow')}
      </Button>
    </div>
  );
}

const asRows = (value: unknown): Record<string, string>[] =>
  Array.isArray(value)
    ? value
        .filter((row): row is Record<string, unknown> => typeof row === 'object' && row !== null)
        .map((row) =>
          Object.fromEntries(
            Object.entries(row).map(([key, item]) => [key, typeof item === 'string' ? item : '']),
          ),
        )
    : [];

const asString = (value: unknown): string => (typeof value === 'string' ? value : '');
const asLines = (value: unknown): string[] => (Array.isArray(value) ? value.map(String) : []);
const asRecord = (value: unknown): Record<string, string> =>
  typeof value === 'object' && value !== null && !Array.isArray(value)
    ? Object.fromEntries(Object.entries(value as Record<string, unknown>).map(([k, v]) => [k, String(v)]))
    : {};
