// SPDX-License-Identifier: Apache-2.0
import type { Edge } from '@xyflow/react';
import { CheckCircle2Icon, CircleHelpIcon, SparklesIcon, TriangleAlertIcon } from 'lucide-react';
import { useMemo, useState } from 'react';
import { useTranslation } from 'react-i18next';
import { Can, ResourceForm } from '@/components/patterns';
import { Badge } from '@/components/ui/badge';
import { Button } from '@/components/ui/button';
import { CodeBlock } from '@/components/ui/code-block';
import { Dialog, DialogContent, DialogDescription, DialogHeader, DialogTitle } from '@/components/ui/dialog';
import { DagImportError, fromDag } from '@/features/editor/from-dag';
import type { GraalNode } from '@/features/editor/graph-flow';
import { pipelineFields, pipelineSchema } from '../ai-forms';
import { AiProblem } from '../ai-problem';
import { generateGraph, type GeneratedGraph, type GeneratedGraphStatus } from './assist-api';

const STATUS_VARIANT: Record<GeneratedGraphStatus, 'success' | 'destructive' | 'warning'> = {
  valid: 'success',
  invalid: 'destructive',
  unverified: 'warning',
};
const STATUS_ICON = {
  valid: CheckCircle2Icon,
  invalid: TriangleAlertIcon,
  unverified: CircleHelpIcon,
} as const;

/** Le DAG rendu est-il chargeable dans le canevas ? Sinon, le refus NOMMÉ de `fromDag`. */
export function importGenerated(
  dag: Record<string, unknown> | undefined,
): { ok: true; nodes: GraalNode[]; edges: Edge[] } | { ok: false; error: DagImportError | Error } {
  try {
    return { ok: true, ...fromDag(dag) };
  } catch (error) {
    return { ok: false, error: error instanceof Error ? error : new Error(String(error)) };
  }
}

/**
 * « Décrire le pipeline » (éditeur low-code) : une description en langage naturel →
 * `POST /graphs/generate` → un DAG du moteur, vérifié par lui (`valid`), refusé (`invalid`) ou non
 * vérifié faute de moteur (`unverified`). Rien n'est remplacé sans l'accord de l'utilisateur :
 * « Charger dans l'éditeur » remplace le canevas (non enregistré : « Enregistrer » reste à faire).
 */
export function PipelineDialog({
  open,
  onOpenChange,
  projectId,
  tenantId,
  onLoad,
}: {
  open: boolean;
  onOpenChange: (open: boolean) => void;
  projectId: string | undefined;
  tenantId: string;
  onLoad: (flow: { nodes: GraalNode[]; edges: Edge[] }) => void;
}) {
  const { t } = useTranslation();
  const [result, setResult] = useState<GeneratedGraph | undefined>();
  const [error, setError] = useState<unknown>();
  const imported = useMemo(() => (result?.dag ? importGenerated(result.dag) : undefined), [result]);
  const status = result?.status ?? 'unverified';
  const Icon = STATUS_ICON[status];
  return (
    <Dialog
      open={open}
      onOpenChange={(next) => {
        onOpenChange(next);
        if (!next) {
          setResult(undefined);
          setError(undefined);
        }
      }}
    >
      <DialogContent className="sm:max-w-2xl" data-testid="pipeline-dialog">
        <DialogHeader>
          <DialogTitle className="flex items-center gap-2">
            <SparklesIcon className="size-4 text-agent" aria-hidden />
            {t('ai.assist.pipeline.title')}
          </DialogTitle>
          <DialogDescription>{t('ai.assist.pipeline.subtitle')}</DialogDescription>
        </DialogHeader>
        {!projectId ? (
          <p className="text-control text-muted-foreground">{t('ai.assist.pipeline.noProject')}</p>
        ) : (
          <div className="max-h-[70vh] space-y-4 overflow-auto">
            <Can
              permission="/llm/use"
              resource={{ type: 'project', id: projectId }}
              mode="hide"
              fallback={<p className="text-control text-muted-foreground">{t('ai.assist.code.forbidden')}</p>}
            >
              <ResourceForm
                mode="create"
                schema={pipelineSchema()}
                fields={pipelineFields(t)}
                initialValues={{ description: '', language: 'pandas' }}
                submitLabel={t('ai.assist.pipeline.run')}
                onCreate={async (payload) => {
                  const values = payload as { description: string; language: string };
                  setError(undefined);
                  try {
                    setResult(
                      await generateGraph({
                        project_id: projectId,
                        description: values.description.trim(),
                        language: values.language,
                      }),
                    );
                  } catch (failure) {
                    setResult(undefined);
                    setError(failure);
                  }
                }}
                testId="pipeline-form"
              />
            </Can>
            {error !== undefined && <AiProblem error={error} testId="pipeline-error" />}
            {result && (
              <section
                className="space-y-3"
                data-testid="pipeline-result"
                data-status={status}
                data-tenant={tenantId}
              >
                <div className="flex flex-wrap items-center gap-2">
                  <Badge variant={STATUS_VARIANT[status]} className="gap-1" data-testid="pipeline-status">
                    <Icon className="size-3" aria-hidden />
                    {t(`ai.assist.pipeline.status.${status}`)}
                  </Badge>
                  <span className="text-2xs text-muted-foreground">
                    {t('ai.assist.pipeline.attempts', {
                      count: result.attempts ?? 1,
                      model: result.model ?? '—',
                    })}
                  </span>
                </div>
                <p className="text-control text-muted-foreground">
                  {t(`ai.assist.pipeline.statusHelp.${status}`)}
                </p>
                {result.error && (
                  <p className="font-mono text-2xs break-all text-danger-text">{result.error}</p>
                )}
                {(result.history?.length ?? 0) > 0 && (
                  <details className="text-2xs text-muted-foreground">
                    <summary className="cursor-pointer">{t('ai.assist.pipeline.history')}</summary>
                    <ol className="mt-1 list-decimal space-y-0.5 pl-5 font-mono">
                      {result.history?.map((entry, index) => (
                        <li key={index}>{entry}</li>
                      ))}
                    </ol>
                  </details>
                )}
                <CodeBlock
                  code={JSON.stringify(result.dag ?? {}, null, 2)}
                  label={t('ai.assist.pipeline.dag')}
                  maxHeight="max-h-64"
                />
                {imported && !imported.ok && (
                  <p
                    className="rounded-lg border border-warning/30 bg-warning-subtle px-3 py-2 text-control text-warning-text"
                    role="alert"
                    data-testid="pipeline-import-refused"
                  >
                    {t('ai.assist.pipeline.importRefused', {
                      detail:
                        imported.error instanceof DagImportError
                          ? `${imported.error.taskId} (${imported.error.reason})`
                          : imported.error.message,
                    })}
                  </p>
                )}
                <div className="flex items-center gap-2 border-t pt-3">
                  <Button
                    disabled={!imported?.ok}
                    onClick={() => {
                      if (imported?.ok) {
                        onLoad({ nodes: imported.nodes, edges: imported.edges });
                        onOpenChange(false);
                        setResult(undefined);
                      }
                    }}
                    data-testid="pipeline-load"
                  >
                    {t('ai.assist.pipeline.load')}
                  </Button>
                  <span className="text-2xs text-muted-foreground">{t('ai.assist.pipeline.loadHint')}</span>
                </div>
              </section>
            )}
          </div>
        )}
      </DialogContent>
    </Dialog>
  );
}
