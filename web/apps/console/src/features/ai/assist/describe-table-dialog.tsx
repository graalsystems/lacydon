// SPDX-License-Identifier: Apache-2.0
import { useQuery } from '@tanstack/react-query';
import { PenLineIcon, SparklesIcon } from 'lucide-react';
import { useState } from 'react';
import { useTranslation } from 'react-i18next';
import { toast } from 'sonner';
import { projectsQuery } from '@/api/queries';
import { Can, ResourceForm } from '@/components/patterns';
import { Badge } from '@/components/ui/badge';
import { Button } from '@/components/ui/button';
import { Dialog, DialogContent, DialogDescription, DialogHeader, DialogTitle } from '@/components/ui/dialog';
import { Spinner } from '@/components/ui/spinner';
import { pickProject, recallProject } from '@/features/shell/current-project';
import { describeFields, describeSchema } from '../ai-forms';
import { AiProblem, aiProblemText } from '../ai-problem';
import { describeTable, isGeneratedDescription, type TableDescriptionResult } from './assist-api';

/** Le badge « générée » d'une table dont la description vient de l'assistant, non revue depuis. */
export function GeneratedBadge({ metadata }: { metadata: Record<string, unknown> | undefined }) {
  const { t } = useTranslation();
  if (!isGeneratedDescription(metadata)) return null;
  return (
    <Badge variant="agent" className="gap-1" data-testid="catalog-description-generated">
      <SparklesIcon className="size-3" aria-hidden />
      {t('ai.assist.describe.generatedBadge')}
    </Badge>
  );
}

type Profile = Record<string, unknown>;
const cell = (value: unknown) =>
  value === undefined || value === null
    ? '—'
    : typeof value === 'object'
      ? JSON.stringify(value)
      : String(value);

/**
 * « Générer la description » d'une table du catalogue (`POST /assist/tables/describe`) : un aperçu
 * d'abord (schéma, échantillon lu SOUS LES DROITS de l'utilisateur, profil), puis « Écrire au
 * catalogue » (`apply: true`, `/catalog/edit`) qui marque la table `graal.ai.description = generated`
 * pour qu'un humain la valide. Les jetons sont imputés au projet choisi.
 */
export function DescribeTableButton({
  tenantId,
  layer,
  database,
  table,
  catalogId,
  onApplied,
}: {
  tenantId: string;
  layer: string;
  database: string;
  table: string;
  catalogId: string;
  onApplied: () => Promise<unknown>;
}) {
  const { t } = useTranslation();
  const [open, setOpen] = useState(false);
  const [preview, setPreview] = useState<
    { result: TableDescriptionResult; projectId: string; rows?: number } | undefined
  >();
  const [error, setError] = useState<unknown>();
  const [applying, setApplying] = useState(false);
  const projects = useQuery(projectsQuery(tenantId));
  const options = (projects.data?.items ?? [])
    .filter((project): project is typeof project & { id: string } => Boolean(project.id))
    .map((project) => ({ value: project.id, label: project.name ?? project.id }));
  const defaultProject = pickProject(
    options.map((option) => option.value),
    recallProject(tenantId),
  );

  const apply = async () => {
    if (!preview) return;
    setApplying(true);
    try {
      await describeTable({
        project_id: preview.projectId,
        layer_id: layer,
        database_id: database,
        table,
        ...(preview.rows ? { sample_rows: preview.rows } : {}),
        apply: true,
      });
      toast.success(t('ai.assist.describe.applied', { table }));
      await onApplied();
      setOpen(false);
      setPreview(undefined);
    } catch (failure) {
      toast.error(aiProblemText(t, failure));
    } finally {
      setApplying(false);
    }
  };

  const profile: Profile[] = preview?.result.profile ?? [];
  const columns = [...new Set(profile.flatMap((row) => Object.keys(row)))];

  return (
    <>
      <Button variant="outline" onClick={() => setOpen(true)} data-testid="catalog-describe">
        <SparklesIcon className="text-agent" />
        {t('ai.assist.describe.action')}
      </Button>
      <Dialog
        open={open}
        onOpenChange={(next) => {
          setOpen(next);
          if (!next) {
            setPreview(undefined);
            setError(undefined);
          }
        }}
      >
        <DialogContent className="sm:max-w-2xl" data-testid="describe-dialog">
          <DialogHeader>
            <DialogTitle className="flex items-center gap-2">
              <SparklesIcon className="size-4 text-agent" aria-hidden />
              {t('ai.assist.describe.title', { table })}
            </DialogTitle>
            <DialogDescription>{t('ai.assist.describe.subtitle')}</DialogDescription>
          </DialogHeader>
          <div className="max-h-[70vh] space-y-4 overflow-auto">
            {projects.isPending ? (
              <Spinner />
            ) : (
              <ResourceForm
                mode="create"
                schema={describeSchema()}
                fields={describeFields(t, options)}
                initialValues={{ projectId: defaultProject ?? '', sampleRows: 50 }}
                submitLabel={t('ai.assist.describe.preview')}
                onCreate={async (payload) => {
                  const values = payload as { projectId: string; sampleRows?: number };
                  setError(undefined);
                  try {
                    const result = await describeTable({
                      project_id: values.projectId,
                      layer_id: layer,
                      database_id: database,
                      table,
                      ...(values.sampleRows ? { sample_rows: values.sampleRows } : {}),
                    });
                    setPreview({
                      result,
                      projectId: values.projectId,
                      ...(values.sampleRows ? { rows: values.sampleRows } : {}),
                    });
                  } catch (failure) {
                    setPreview(undefined);
                    setError(failure);
                  }
                }}
                testId="describe-form"
              />
            )}
            {error !== undefined && <AiProblem error={error} testId="describe-error" />}
            {preview && (
              <section className="space-y-3" data-testid="describe-preview">
                <p className="text-caption text-muted-foreground uppercase">
                  {t('ai.assist.describe.proposal')}
                </p>
                <p
                  className="rounded-lg border bg-surface-1 px-3 py-2 text-body leading-6 whitespace-pre-wrap text-foreground"
                  data-testid="describe-text"
                >
                  {preview.result.description}
                </p>
                <p className="text-2xs text-muted-foreground">
                  {preview.result.sample_error
                    ? t('ai.assist.describe.sampleFailed', { detail: preview.result.sample_error })
                    : t('ai.assist.describe.sampleRead', { count: preview.result.sample_rows ?? 0 })}
                  {' · '}
                  {t('ai.common.modelUsage', { model: preview.result.model ?? '—', total: 0 })}
                </p>
                {profile.length > 0 && (
                  <details className="text-2xs" data-testid="describe-profile">
                    <summary className="cursor-pointer text-muted-foreground">
                      {t('ai.assist.describe.profile', { count: profile.length })}
                    </summary>
                    <dl className="mt-2 space-y-1 font-mono">
                      {profile.map((row, index) => (
                        <div key={index} className="flex flex-wrap gap-x-3 border-b pb-1">
                          {columns.map((column) => (
                            <span key={column}>
                              <span className="text-muted-foreground">{column}=</span>
                              <span className="text-foreground">{cell(row[column])}</span>
                            </span>
                          ))}
                        </div>
                      ))}
                    </dl>
                  </details>
                )}
                <div className="flex items-center gap-2 border-t pt-3">
                  <Can
                    permission="/catalog/edit"
                    resource={{ type: 'catalog', id: catalogId }}
                    mode="disable"
                  >
                    <Button onClick={() => void apply()} disabled={applying} data-testid="describe-apply">
                      {applying ? <Spinner /> : <PenLineIcon />}
                      {t('ai.assist.describe.apply')}
                    </Button>
                  </Can>
                  <span className="text-2xs text-muted-foreground">{t('ai.assist.describe.applyHint')}</span>
                </div>
              </section>
            )}
          </div>
        </DialogContent>
      </Dialog>
    </>
  );
}
