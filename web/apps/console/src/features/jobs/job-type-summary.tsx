// SPDX-License-Identifier: Apache-2.0
import type { ReactNode } from 'react';
import { useTranslation } from 'react-i18next';
import { visibleFields, type FieldSpec } from '@/components/patterns';
import { CodeBlock } from '@/components/ui/code-block';
import {
  displayValue,
  maskSecrets,
  SECRET_MASK,
  useAssessConnections,
  useJobCatalogs,
  useSqoopConnections,
} from './job-type-options';
import { bindingsOf } from './connection-bindings';
import { JobBindingsSummary } from './job-bindings';
import { holdsSecret, JOB_TYPE_REGISTRY, NO_CHOICE, SECRET_OPTION_KEY } from './job-types';
import { EntityRef } from '@/features/references/entity-ref';
import { isJobType, type JobType } from './types';

/** Champs dont la valeur se lit en bloc (script, requête, notebook) plutôt que sur une ligne. */
const BLOCK_KINDS: readonly FieldSpec['kind'][] = ['script', 'textarea', 'textfile'];

/**
 * Onglet Résumé — la configuration PROPRE au type du job (`options`, discriminant `type`), lue avec les
 * champs mêmes de l'assistant : image, commande, cible dbt, script… ; puis les variables
 * d'environnement, les paramètres du job, et les clés du contrat qu'aucun champ ne porte
 * (`init_steps`, `connections`…), en JSON. Les secrets ne sont jamais affichés.
 */
export function JobTypeSummary({
  tenantId,
  projectId,
  options,
  parameters,
}: {
  tenantId: string;
  projectId: string;
  options: Record<string, unknown>;
  parameters: string[] | undefined;
}) {
  const { t } = useTranslation();
  const type: JobType = isJobType(options['type']) ? options['type'] : 'python';
  const editor = JOB_TYPE_REGISTRY[type].editor(options);
  const { catalogs } = useJobCatalogs(tenantId, { graphs: false, libraries: type === 'sas' });
  const connections = useSqoopConnections(tenantId, projectId, type);
  const assess = useAssessConnections(tenantId, projectId, type);
  const fields = visibleFields(editor.fields(t, { ...catalogs, connections, ...assess }), editor.values);
  const env = Object.entries((options['env'] ?? {}) as Record<string, unknown>);
  const notSet = <span className="text-muted-foreground">{t('jobs.summary.notSet')}</span>;

  return (
    <section className="space-y-3" aria-labelledby="job-type-summary-title" data-testid="job-type-summary">
      <h3 id="job-type-summary-title" className="text-caption text-muted-foreground uppercase">
        {t('jobs.summary.title', { type: t(`jobTypes.${type}`) })}
      </h3>
      <dl className="grid gap-x-8 gap-y-3 text-control sm:grid-cols-2">
        {fields.map((field) => {
          const value = editor.values[field.name];
          // Une connexion du projet (ou une liste) : par son NOM, avec un lien (règle 21) ; les « Connexions
          // réseau » nomment aussi celles qu'une liaison ouvre (graal-api les ajoute à la sortie du run).
          if (editor.connectionFields.includes(field.name))
            return (
              <SummaryRow key={field.name} label={field.label} testId={`job-option-${field.name}`}>
                <ConnectionList
                  tenantId={tenantId}
                  projectId={projectId}
                  ids={connectionIds(value)}
                  bound={
                    field.name === editor.networkField ? bindingsOf(options).map((b) => b.connection_id) : []
                  }
                  empty={
                    value === NO_CHOICE ? (
                      <span className="text-muted-foreground">{displayValue(value, field.options)}</span>
                    ) : (
                      notSet
                    )
                  }
                />
              </SummaryRow>
            );
          const text =
            field.kind === 'secret'
              ? holdsSecret(options)
                ? SECRET_MASK
                : ''
              : field.kind === 'switch'
                ? value === true
                  ? t('jobs.summary.yes')
                  : t('jobs.summary.no')
                : BLOCK_KINDS.includes(field.kind)
                  ? ''
                  : displayValue(value, field.options);
          const block = BLOCK_KINDS.includes(field.kind)
            ? Array.isArray(value)
              ? value.map(String).join('\n')
              : typeof value === 'string'
                ? value
                : ''
            : '';
          if (block.trim() !== '')
            return (
              <div key={field.name} className="sm:col-span-2" data-testid={`job-option-${field.name}`}>
                <dt className="sr-only">{field.label}</dt>
                <dd>
                  <CodeBlock code={block} label={field.label} wrap maxHeight="max-h-64" />
                </dd>
              </div>
            );
          return (
            <SummaryRow key={field.name} label={field.label} testId={`job-option-${field.name}`}>
              {text !== '' ? (
                <span className="font-mono text-xs break-all">{text}</span>
              ) : field.name === 'dockerImage' ? (
                // `docker_image` vide : l'image de runtime du type, fournie par la plateforme (jamais « — »).
                <span className="text-muted-foreground">{t('jobs.summary.platformImage', { type })}</span>
              ) : (
                notSet
              )}
            </SummaryRow>
          );
        })}
        <SummaryRow label={t('jobs.fields.env')} testId="job-option-env">
          {env.length === 0 ? (
            notSet
          ) : (
            <span className="flex flex-col items-end gap-0.5 font-mono text-xs">
              {env.map(([key, value]) => (
                <span key={key} className="break-all">
                  {key}={SECRET_OPTION_KEY.test(key) ? SECRET_MASK : String(value)}
                </span>
              ))}
            </span>
          )}
        </SummaryRow>
        <SummaryRow label={t('jobs.fields.parameters')} testId="job-option-parameters">
          {parameters && parameters.length > 0 ? (
            <span className="font-mono text-xs break-all">{parameters.join(' ')}</span>
          ) : (
            notSet
          )}
        </SummaryRow>
        {bindingsOf(options).length === 0 && (
          <SummaryRow label={t('connectionBindings.field')} testId="job-option-connection-bindings">
            <span className="text-muted-foreground">{t('connectionBindings.summary.none')}</span>
          </SummaryRow>
        )}
      </dl>
      {/* ADR 0109 : les connexions liées, par leur nom, avec les variables que chaque run reçoit. */}
      <JobBindingsSummary tenantId={tenantId} projectId={projectId} options={options} />
      {editor.unedited.length > 0 && (
        <div className="space-y-2" data-testid="job-type-summary-other">
          <p className="text-2xs text-muted-foreground">{t('jobs.summary.otherHint')}</p>
          {editor.unedited.map((key) => (
            <div key={key} data-testid={`job-option-raw-${key}`}>
              {key === 'definition' ? (
                <dl className="text-control">
                  <SummaryRow label={key}>
                    <span className="text-muted-foreground">
                      {t('jobs.summary.dag', { count: dagTasks(options[key]) })}
                    </span>
                  </SummaryRow>
                </dl>
              ) : (
                <CodeBlock
                  code={JSON.stringify((maskSecrets(options) as Record<string, unknown>)[key], null, 2)}
                  label={key}
                  wrap
                  maxHeight="max-h-64"
                />
              )}
            </div>
          ))}
        </div>
      )}
    </section>
  );
}

/** Les identifiants de connexion d'un champ : une liste, ou un sélecteur (« aucune » exclue). */
const connectionIds = (value: unknown): string[] =>
  (Array.isArray(value) ? value : [value]).filter(
    (item): item is string => typeof item === 'string' && item.trim() !== '' && item !== NO_CHOICE,
  );

/**
 * Des connexions du projet par leur nom et un lien (`EntityRef`, une seule requête : la liste du projet) ;
 * `bound` : les connexions LIÉES absentes de `ids`, marquées « par liaison ».
 */
function ConnectionList({
  tenantId,
  projectId,
  ids,
  bound,
  empty,
}: {
  tenantId: string;
  projectId: string;
  ids: string[];
  bound: string[];
  empty: ReactNode;
}) {
  const { t } = useTranslation();
  const viaBinding = [...new Set(bound)].filter((id) => id !== '' && !ids.includes(id));
  if (ids.length === 0 && viaBinding.length === 0) return empty;
  const entries = [
    ...ids.map((id) => ({ id, bound: false })),
    ...viaBinding.map((id) => ({ id, bound: true })),
  ];
  return (
    <ul className="flex flex-col items-end gap-0.5">
      {entries.map((entry) => (
        <li
          key={`${entry.bound ? 'bound' : 'cited'}-${entry.id}`}
          className="inline-flex items-center gap-1.5"
          data-testid="job-option-connection"
          data-bound={entry.bound || undefined}
        >
          <EntityRef
            tenantId={tenantId}
            kind="connection"
            id={entry.id}
            scope={{ projectId }}
            className="text-xs"
          />
          {entry.bound && (
            <span className="text-2xs text-muted-foreground">{t('jobs.summary.viaBinding')}</span>
          )}
        </li>
      ))}
    </ul>
  );
}

const dagTasks = (dag: unknown): number => {
  const tasks = (dag as { tasks?: unknown } | null | undefined)?.tasks;
  return Array.isArray(tasks) ? tasks.length : 0;
};

function SummaryRow({ label, children, testId }: { label: string; children: ReactNode; testId?: string }) {
  return (
    <div className="flex items-baseline justify-between gap-4 border-b pb-2" data-testid={testId}>
      <dt className="shrink-0 text-muted-foreground">{label}</dt>
      <dd className="min-w-0 text-right text-foreground">{children}</dd>
    </div>
  );
}
