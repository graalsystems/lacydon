// SPDX-License-Identifier: Apache-2.0
import { SparklesIcon } from 'lucide-react';
import { useState } from 'react';
import { useTranslation } from 'react-i18next';
import { Button } from '@/components/ui/button';
import { Sheet, SheetContent, SheetDescription, SheetHeader, SheetTitle } from '@/components/ui/sheet';
import { CodeAssistantPanel } from './code-assistant-panel';

/**
 * Le code qu'on sait lire dans les options d'un job : le script (`lines`, une ligne par entrée), une
 * requête (`query`, `sql`) ou un code en ligne (`code`). Rien d'autre n'est deviné.
 */
export function jobCode(options: Record<string, unknown> | undefined): { code: string; language: string } {
  const type = typeof options?.['type'] === 'string' ? options['type'] : '';
  const lines = options?.['lines'];
  const text = (key: string) => (typeof options?.[key] === 'string' ? (options[key] as string) : '');
  const code = Array.isArray(lines)
    ? lines.filter((line): line is string => typeof line === 'string').join('\n')
    : text('query') || text('sql') || text('code');
  const language = /sql|trino|dbt/u.test(type)
    ? 'sql'
    : /bash|shell/u.test(type)
      ? 'bash'
      : /scala/u.test(type)
        ? 'scala'
        : /^r$|rscript/u.test(type)
          ? 'r'
          : 'python';
  return { code, language };
}

/** Bouton « Assistant de code » du détail d'un job : un panneau latéral prérempli avec son script. */
export function JobCodeAssistant({
  projectId,
  options,
}: {
  projectId: string;
  options: Record<string, unknown> | undefined;
}) {
  const { t } = useTranslation();
  const [open, setOpen] = useState(false);
  const { code, language } = jobCode(options);
  return (
    <>
      <Button variant="outline" onClick={() => setOpen(true)} data-testid="job-code-assistant">
        <SparklesIcon className="text-agent" />
        {t('ai.assist.code.open')}
      </Button>
      <Sheet open={open} onOpenChange={setOpen}>
        <SheetContent className="w-full overflow-auto sm:max-w-2xl" data-testid="job-code-assistant-sheet">
          <SheetHeader>
            <SheetTitle>{t('ai.assist.code.title')}</SheetTitle>
            <SheetDescription>{t('ai.assist.code.sheetSubtitle')}</SheetDescription>
          </SheetHeader>
          <div className="px-4 pb-6">
            {open && (
              <CodeAssistantPanel
                projectId={projectId}
                initialCode={code}
                language={language}
                testId="job-code-assistant-panel"
              />
            )}
          </div>
        </SheetContent>
      </Sheet>
    </>
  );
}
