// SPDX-License-Identifier: Apache-2.0
import { FileTextIcon } from 'lucide-react';
import { useMemo, useState } from 'react';
import { useTranslation } from 'react-i18next';
import { cn } from '@/lib/utils';
import type { RagAnswer, RagHit } from './rag-api';
import { citedNumbers, splitCitations } from './citations';

/**
 * Une réponse sourcée : le texte, chaque `[n]` connu devenu un bouton qui désigne son extrait, puis
 * la liste numérotée des extraits (titre, source, rang dans le document, score, passage). Les
 * extraits cités sont marqués ; les autres restent visibles — ce sont ceux que le modèle a reçus.
 */
export function RagAnswerView({ answer, testId = 'rag-answer' }: { answer: RagAnswer; testId?: string }) {
  const { t } = useTranslation();
  const sources = useMemo(() => answer.sources ?? [], [answer.sources]);
  const known = useMemo(() => new Set(sources.map((source, index) => source.n ?? index + 1)), [sources]);
  const parts = useMemo(() => splitCitations(answer.answer ?? '', known), [answer.answer, known]);
  const cited = new Set([...(answer.cited ?? []), ...citedNumbers(parts)]);
  const [focused, setFocused] = useState<number | undefined>();
  const focus = (n: number) => {
    setFocused(n);
    document
      .getElementById(`${testId}-source-${n}`)
      ?.scrollIntoView?.({ block: 'nearest', behavior: 'smooth' });
  };
  return (
    <div className="space-y-3" data-testid={testId}>
      <p className="text-body leading-6 whitespace-pre-wrap text-foreground" data-testid={`${testId}-text`}>
        {parts.map((part, index) =>
          part.kind === 'text' ? (
            <span key={index}>{part.text}</span>
          ) : (
            <button
              key={index}
              type="button"
              onClick={() => focus(part.n)}
              className="mx-0.5 inline-flex h-4 min-w-4 items-center justify-center rounded-sm bg-agent-subtle px-1 align-text-top font-mono text-2xs text-agent-text underline-offset-2 hover:underline focus-visible:ring-2 focus-visible:ring-ring focus-visible:outline-none"
              aria-label={t('ai.rag.chat.citeLabel', { n: part.n })}
              data-testid={`${testId}-cite-${part.n}`}
            >
              {part.n}
            </button>
          ),
        )}
      </p>
      {sources.length > 0 && (
        <div className="space-y-1.5">
          <p className="text-caption text-muted-foreground uppercase">{t('ai.rag.chat.sources')}</p>
          <ol className="space-y-1.5">
            {sources.map((source, index) => {
              const n = source.n ?? index + 1;
              return (
                <HitCard
                  key={`${source.chunk_id ?? index}`}
                  id={`${testId}-source-${n}`}
                  n={n}
                  hit={source}
                  cited={cited.has(n)}
                  focused={focused === n}
                  testId={`${testId}-source-${n}`}
                />
              );
            })}
          </ol>
        </div>
      )}
      {(answer.model || answer.usage) && (
        <p className="font-mono text-2xs text-muted-foreground">
          {t('ai.common.modelUsage', {
            model: answer.model ?? '—',
            total: answer.usage?.total_tokens ?? 0,
          })}
        </p>
      )}
    </div>
  );
}

export function HitCard({
  id,
  n,
  hit,
  cited = false,
  focused = false,
  testId,
}: {
  id?: string;
  n?: number;
  hit: RagHit;
  cited?: boolean;
  focused?: boolean;
  testId?: string;
}) {
  const { t, i18n } = useTranslation();
  return (
    <li
      id={id}
      className={cn(
        'rounded-lg border bg-background px-3 py-2',
        cited && 'border-agent/40',
        focused && 'ring-2 ring-agent/50',
      )}
      data-testid={testId}
      data-cited={cited ? 'true' : 'false'}
    >
      <div className="flex items-center gap-2 text-xs">
        {n !== undefined && (
          <span className="inline-flex h-4 min-w-4 items-center justify-center rounded-sm bg-surface-2 px-1 font-mono text-2xs text-muted-foreground">
            {n}
          </span>
        )}
        <FileTextIcon className="size-3.5 text-muted-foreground" aria-hidden />
        <span className="min-w-0 flex-1 truncate font-medium text-foreground">{hit.title ?? '—'}</span>
        {cited && <span className="text-2xs text-agent-text">{t('ai.rag.chat.cited')}</span>}
        {hit.score !== undefined && (
          <span className="font-mono text-2xs text-muted-foreground">
            {t('ai.rag.search.score', {
              score: new Intl.NumberFormat(i18n.language, { maximumFractionDigits: 3 }).format(hit.score),
            })}
          </span>
        )}
      </div>
      {(hit.source || hit.ordinal !== undefined) && (
        <p className="mt-0.5 truncate font-mono text-2xs text-muted-foreground">
          {hit.source ?? ''}
          {hit.ordinal !== undefined ? ` · ${t('ai.rag.search.ordinal', { n: hit.ordinal + 1 })}` : ''}
        </p>
      )}
      {hit.content && (
        <p className="mt-1 line-clamp-4 text-xs leading-5 text-muted-foreground">{hit.content}</p>
      )}
    </li>
  );
}
