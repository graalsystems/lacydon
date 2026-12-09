// SPDX-License-Identifier: Apache-2.0
import type { TFunction } from 'i18next';
import { Trash2Icon } from 'lucide-react';
import { useMemo, useState, type FocusEvent } from 'react';
import { useTranslation } from 'react-i18next';
import { toast } from 'sonner';
import type { ContractTask, ContractWorkflowInput } from '@/api/contract';
import { FormFields, type FieldOption, type FieldSpec, type FormValues } from '@/components/patterns';
import { Button } from '@/components/ui/button';
import { ScrollArea } from '@/components/ui/scroll-area';
import { cn } from '@/lib/utils';
import { fieldLabel, problemMessage } from './problem-text';
import {
  contractKeyOf,
  FAN_OUT_TYPES,
  hasEnumLabel,
  hasHelp,
  isStepType,
  LONG_TIMEOUT_TYPES,
  RETRIABLE_TYPES,
  STEP_FIELDS,
  STEP_ICONS,
  STEP_TONES,
  TARGET_TYPES,
  TRIGGER_RULES,
  UNKNOWN_STEP_ICON,
  type Codec,
  type OptionSource,
  type StepField,
} from './step-types';
import {
  ITEM_REFERENCES,
  paramReference,
  RUN_REFERENCES,
  stepOutputsReference,
  stepStatusReference,
} from './templates';
import { useLiveForm } from './use-live-form';
import { NONE_OPTION, readValue, writeValue, type Problem } from './workflow-graph';

/** Un champ du panneau : sa description pour `FormFields` et son codage vers le contrat. */
type PanelField = { spec: FieldSpec; key: string; codec: Codec; template: boolean };

const textKinds = new Set(['text', 'textarea']);

function selectOptions(
  t: TFunction,
  current: unknown,
  options: FieldOption[],
  withNone: boolean,
): FieldOption[] {
  const value = typeof current === 'string' ? current : '';
  const known = value === '' || options.some((option) => option.value === value);
  return [
    ...(withNone ? [{ value: NONE_OPTION, label: t('workflowEditor.options.none') }] : []),
    ...(known ? [] : [{ value, label: value }]),
    ...options,
  ];
}

/** Les champs d'une étape : les siens (selon son type), puis l'exécution et la cible. */
function panelFields(
  t: TFunction,
  task: ContractTask,
  options: Partial<Record<OptionSource, FieldOption[]>>,
): { own: PanelField[]; rest: PanelField[] } {
  const type = task.type ?? '';
  const own: PanelField[] = (isStepType(type) ? STEP_FIELDS[type] : [])
    .filter((field) => !field.visibleWhen || field.visibleWhen(task))
    .map((field) => typeField(t, task, field, options));
  const common: PanelField[] = [
    plain('trigger_rule', 'text', {
      kind: 'select',
      options: [
        { value: NONE_OPTION, label: t('workflowEditor.options.none') },
        ...TRIGGER_RULES.map((rule) => ({ value: rule, label: t(`workflowEditor.triggerRules.${rule}`) })),
      ],
      description: t('workflowEditor.commonHelp.trigger_rule'),
    }),
    ...(RETRIABLE_TYPES.includes(type) || !isStepType(type)
      ? [
          plain('retries', 'int', {
            kind: 'number',
            min: 0,
            max: 10,
            description: t('workflowEditor.commonHelp.retries'),
          }),
          plain('retry_delay_seconds', 'int', { kind: 'number', min: 0, max: 86_400 }),
        ]
      : []),
    ...(type !== 'error' && type !== 'condition'
      ? [
          plain('timeout_seconds', 'int', {
            kind: 'number',
            min: 1,
            max: LONG_TIMEOUT_TYPES.includes(type) ? 604_800 : 86_400,
            description: t('workflowEditor.commonHelp.timeout_seconds'),
          }),
        ]
      : []),
    ...(FAN_OUT_TYPES.includes(type) || !isStepType(type)
      ? [
          {
            ...plain('for_each', 'text', {
              kind: 'textarea',
              rows: 2,
              wide: true,
              placeholder: '{{ steps.list.outputs.files }}',
              description: t('workflowEditor.commonHelp.for_each'),
            }),
            template: true,
          },
          ...(task.for_each
            ? [
                plain('max_parallel', 'int', {
                  kind: 'number',
                  min: 1,
                  max: 64,
                  description: t('workflowEditor.commonHelp.max_parallel'),
                }),
              ]
            : []),
        ]
      : []),
    plain('lock', 'text', {
      kind: 'text',
      placeholder: 'eco2mix-state',
      description: t('workflowEditor.commonHelp.lock'),
    }),
  ];
  const target: PanelField[] = TARGET_TYPES.includes(type)
    ? (['infrastructure_id', 'device_id'] as const).map((key) => {
        const source: OptionSource = key === 'infrastructure_id' ? 'infrastructures' : 'devices';
        const list = options[source];
        return plain(key, 'text', {
          ...(list
            ? { kind: 'select' as const, options: selectOptions(t, task[key], list, true) }
            : { kind: 'text' as const }),
          description: t('workflowEditor.commonHelp.target'),
        });
      })
    : [];
  return { own, rest: [...common, ...target] };

  function plain(key: string, codec: Codec, spec: Omit<FieldSpec, 'name' | 'label'>): PanelField {
    return { key, codec, template: false, spec: { name: key, label: fieldLabel(t, key), ...spec } };
  }
}

function typeField(
  t: TFunction,
  task: ContractTask,
  field: StepField,
  options: Partial<Record<OptionSource, FieldOption[]>>,
): PanelField {
  const key = contractKeyOf(field);
  const list = field.source ? options[field.source] : undefined;
  const base: FieldSpec = {
    name: field.key,
    kind: field.kind,
    label: t(`workflowEditor.fields.${field.key}`),
    ...(field.required ? { required: true } : {}),
    ...(field.helpKey
      ? { description: t(`workflowEditor.help.${field.helpKey}`) }
      : hasHelp(field.key)
        ? { description: t(`workflowEditor.help.${field.key}`) }
        : {}),
    ...(field.placeholder ? { placeholder: field.placeholder } : {}),
    ...(field.rows ? { rows: field.rows } : {}),
    ...(field.min === undefined ? {} : { min: field.min }),
    ...(field.max === undefined ? {} : { max: field.max }),
  };
  let spec = base;
  if (field.source && list)
    spec = { ...base, kind: 'select', options: selectOptions(t, task[key], list, !field.required) };
  else if (field.source) spec = { ...base, kind: 'text' };
  else if (field.enumValues)
    spec = {
      ...base,
      kind: 'select',
      options: selectOptions(
        t,
        task[key],
        field.enumValues.map((value) => ({
          value,
          label: hasEnumLabel(value) ? t(`workflowEditor.enums.${value}`) : value,
        })),
        !field.required,
      ),
    };
  return { key, codec: field.codec, template: field.template === true, spec };
}

export function StepPanel({
  task,
  upstream,
  inputs,
  problems,
  options,
  onTaskChange,
  onRename,
  onDelete,
}: {
  task: ContractTask;
  /** Les étapes en amont (ancêtres) : ce que les gabarits de l'étape peuvent citer. */
  upstream: string[];
  inputs: readonly ContractWorkflowInput[];
  problems: Problem[];
  options: Partial<Record<OptionSource, FieldOption[]>>;
  onTaskChange: (update: (task: ContractTask) => ContractTask) => void;
  onRename: (name: string) => void;
  onDelete: () => void;
}) {
  const { t } = useTranslation();
  const type = task.type ?? '';
  const known = isStepType(type);
  const Icon = known ? STEP_ICONS[type] : UNKNOWN_STEP_ICON;
  const { own, rest } = panelFields(t, task, options);
  const fields = [...own, ...rest];
  const byName = new Map(fields.map((field) => [field.spec.name, field]));

  // Valeurs de saisie initiales : lues une fois (le panneau est remonté quand l'étape change ailleurs).
  const [initial] = useState<FormValues>(() => ({
    name: task.name ?? '',
    description: typeof task.description === 'string' ? task.description : '',
    ...Object.fromEntries(fields.map((field) => [field.spec.name, readValue(task[field.key], field.codec)])),
    // Les champs masqués selon le fournisseur ou le capteur aussi : ils peuvent réapparaître.
    ...Object.fromEntries(
      (isStepType(type) ? STEP_FIELDS[type] : []).map((field) => [
        field.key,
        readValue(task[contractKeyOf(field)], field.codec),
      ]),
    ),
  }));

  const errors = useMemo(() => {
    const out: Record<string, string> = {};
    for (const problem of problems) {
      const name = formNameOf(problem.field, type);
      if (name && !(name in out)) out[name] = problemMessage(t, problem, type);
    }
    return out;
  }, [problems, t, type]);
  const orphanProblems = problems.filter((problem) => {
    const name = formNameOf(problem.field, type);
    return !name || (name !== 'name' && name !== 'description' && !byName.has(name));
  });

  const onChange = (name: string, value: unknown) => {
    if (name === 'name') onRename(typeof value === 'string' ? value : '');
    else if (name === 'description')
      onTaskChange((current) => writeValue(current, 'description', value, 'text'));
    else {
      const field = byName.get(name);
      if (field) onTaskChange((current) => writeValue(current, field.key, value, field.codec));
    }
  };
  const form = useLiveForm(initial, onChange, errors);

  // Insertion d'une référence : dans le dernier champ texte gabarit qui a eu le focus.
  const [target, setTarget] = useState<string | null>(null);
  const onFocus = (event: FocusEvent<HTMLDivElement>) => {
    const id = event.target.id;
    if (!id.startsWith('field-')) return;
    const name = id.slice('field-'.length);
    const field = byName.get(name);
    setTarget(field && field.template && textKinds.has(field.spec.kind) ? name : null);
  };
  const insert = (reference: string) => {
    const field = target ? byName.get(target) : undefined;
    if (field && target) {
      const current = typeof form.values[target] === 'string' ? (form.values[target] as string) : '';
      form.setValue(
        target,
        current ? `${current}${current.endsWith(' ') ? '' : ' '}${reference}` : reference,
      );
      toast.success(t('workflowEditor.references.inserted', { field: field.spec.label }));
      return;
    }
    void navigator.clipboard?.writeText(reference).then(
      () => toast.success(t('workflowEditor.references.copied')),
      () => undefined,
    );
  };

  const identity: FieldSpec[] = [
    {
      name: 'name',
      kind: 'text',
      label: t('workflowEditor.common.name'),
      required: true,
      description: t('workflowEditor.commonHelp.name'),
      wide: true,
    },
    { name: 'description', kind: 'textarea', label: t('workflowEditor.common.description'), rows: 2 },
  ];
  const ownFields = own.map((field) => ({ ...field.spec, wide: true }));
  const restFields = rest.map((field) => ({ ...field.spec, wide: true }));
  const references = [
    ...upstream.flatMap((step) => [stepOutputsReference(step), stepStatusReference(step)]),
    ...inputs.map((input) => paramReference(input.name)),
    ...(task.for_each ? ITEM_REFERENCES : []),
    ...RUN_REFERENCES,
  ];

  return (
    <ScrollArea className="min-h-0">
      {/* Le focus est suivi au niveau du conteneur : c'est lui qui choisit où insérer une référence. */}
      <div className="space-y-4 p-3" data-testid="workflow-step-panel" onFocus={onFocus}>
        <div className="flex items-start gap-2">
          <span
            className={cn(
              'inline-flex size-7 shrink-0 items-center justify-center rounded-md',
              known ? STEP_TONES[type] : 'bg-surface-2 text-muted-foreground',
            )}
          >
            <Icon className="size-4" aria-hidden />
          </span>
          <div className="min-w-0 flex-1">
            <p className="text-caption text-muted-foreground uppercase">{t('workflowEditor.panel.step')}</p>
            <p className="text-control font-medium text-foreground">
              {known ? t(`workflowEditor.types.${type}`) : t('workflowEditor.typeUnknown', { type })}
            </p>
            {known && (
              <p className="text-2xs text-muted-foreground">{t(`workflowEditor.typeHelp.${type}`)}</p>
            )}
          </div>
          <Button
            type="button"
            variant="ghost"
            size="icon-xs"
            aria-label={t('workflowEditor.actions.deleteStep')}
            data-testid="workflow-step-delete"
            onClick={onDelete}
          >
            <Trash2Icon />
          </Button>
        </div>

        {orphanProblems.length > 0 && (
          <ul
            className="space-y-1 rounded-lg border border-danger/30 bg-danger-subtle px-3 py-2"
            role="alert"
          >
            {orphanProblems.map((problem, index) => (
              <li key={`${problem.code}-${index}`} className="text-2xs text-danger-text">
                {problemMessage(t, problem, type)}
              </li>
            ))}
          </ul>
        )}

        <FormFields fields={identity} form={form} />
        <p className="text-2xs text-muted-foreground">
          <span className="text-caption uppercase">{t('workflowEditor.panel.depends')}</span>{' '}
          <span className="font-mono">
            {(task.depends ?? []).join(', ') || t('workflowEditor.panel.noDepends')}
          </span>
        </p>

        {!known && (
          <p className="rounded-lg border bg-surface-2 px-3 py-2 text-2xs text-muted-foreground">
            {t('workflowEditor.panel.unknownType')}
          </p>
        )}
        {ownFields.length > 0 && (
          <section className="space-y-3">
            <h3 className="text-caption text-muted-foreground uppercase">
              {t('workflowEditor.panel.typeSection')}
            </h3>
            <FormFields fields={ownFields} form={form} />
          </section>
        )}

        <section
          className="space-y-2 rounded-lg border bg-surface-1 p-3"
          data-testid="workflow-step-references"
        >
          <h3 className="text-caption text-muted-foreground uppercase">
            {t('workflowEditor.references.title')}
          </h3>
          <p className="text-2xs text-muted-foreground">{t('workflowEditor.references.help')}</p>
          {upstream.length === 0 && (
            <p className="text-2xs text-subtle-foreground">{t('workflowEditor.references.noUpstream')}</p>
          )}
          <div className="flex flex-wrap gap-1">
            {references.map((reference) => (
              <Button
                key={reference}
                type="button"
                variant="outline"
                size="xs"
                className="font-mono"
                onMouseDown={(event) => event.preventDefault()}
                onClick={() => insert(reference)}
              >
                {reference}
              </Button>
            ))}
          </div>
          <p className="text-2xs text-subtle-foreground">{t('workflowEditor.references.syntax')}</p>
        </section>

        <section className="space-y-3">
          <h3 className="text-caption text-muted-foreground uppercase">
            {t('workflowEditor.panel.commonSection')}
          </h3>
          <FormFields fields={restFields} form={form} />
        </section>
      </div>
    </ScrollArea>
  );
}

/** Le nom de champ du formulaire d'une clé du contrat (`ref` d'un sous-workflow = `workflowRef`). */
const formNameOf = (key: string | undefined, type: string) =>
  key === 'ref' && type === 'workflow' ? 'workflowRef' : key;
