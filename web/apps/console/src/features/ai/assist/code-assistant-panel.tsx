// SPDX-License-Identifier: Apache-2.0
import { SparklesIcon } from 'lucide-react';
import { useState } from 'react';
import { useTranslation } from 'react-i18next';
import { Can, ResourceForm } from '@/components/patterns';
import { CodeBlock } from '@/components/ui/code-block';
import { codeAssistDefaults, codeAssistFields, codeAssistSchema, toCodeAssistPayload } from '../ai-forms';
import { AiProblem } from '../ai-problem';
import { assistCode, type CodeAssistInput, type CodeAssistResult } from './assist-api';

/**
 * Assistant de code réutilisable (`POST /assist/code`) : expliquer, générer ou compléter, imputé au
 * budget du projet. Posé sur la page outil d'un projet et dans le détail d'un job (panneau latéral,
 * prérempli avec le script du job). Le résultat n'écrit RIEN : l'utilisateur le copie s'il le veut.
 */
export function CodeAssistantPanel({
  projectId,
  initialCode = '',
  language = 'python',
  testId = 'code-assistant',
}: {
  projectId: string;
  initialCode?: string;
  language?: string;
  testId?: string;
}) {
  const { t } = useTranslation();
  const [result, setResult] = useState<CodeAssistResult | undefined>();
  const [error, setError] = useState<unknown>();
  return (
    <div className="space-y-4" data-testid={testId}>
      <Can
        permission="/llm/use"
        resource={{ type: 'project', id: projectId }}
        mode="hide"
        fallback={
          <p
            className="rounded-lg border bg-surface-2 px-3 py-2 text-control text-muted-foreground"
            data-testid={`${testId}-forbidden`}
          >
            {t('ai.assist.code.forbidden')}
          </p>
        }
      >
        <ResourceForm
          mode="create"
          schema={codeAssistSchema()}
          fields={codeAssistFields(t)}
          initialValues={codeAssistDefaults(initialCode, language)}
          toPayload={(values) => toCodeAssistPayload(projectId, values)}
          submitLabel={t('ai.assist.code.run')}
          onCreate={async (payload) => {
            setError(undefined);
            try {
              setResult(await assistCode(payload as CodeAssistInput));
            } catch (failure) {
              setResult(undefined);
              setError(failure);
            }
          }}
          testId={`${testId}-form`}
        />
      </Can>
      {error !== undefined && <AiProblem error={error} testId={`${testId}-error`} />}
      {result && (
        <section className="space-y-2" data-testid={`${testId}-result`}>
          <p className="inline-flex items-center gap-1.5 text-caption text-agent-text uppercase">
            <SparklesIcon className="size-3.5" aria-hidden />
            {t(`ai.assist.code.results.${result.mode === 'explain' ? 'explain' : 'code'}`)}
          </p>
          {result.mode === 'explain' ? (
            <p className="rounded-lg border bg-surface-1 px-3 py-2 text-body leading-6 whitespace-pre-wrap text-foreground">
              {result.text}
            </p>
          ) : (
            <CodeBlock code={result.text ?? ''} label={result.language ?? ''} maxHeight="max-h-96" />
          )}
          <p className="font-mono text-2xs text-muted-foreground">
            {t('ai.common.modelUsage', {
              model: result.model ?? '—',
              total: result.usage?.total_tokens ?? 0,
            })}
          </p>
        </section>
      )}
    </div>
  );
}
