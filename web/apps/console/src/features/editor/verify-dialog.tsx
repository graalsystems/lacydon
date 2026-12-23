// SPDX-License-Identifier: Apache-2.0
import { CheckCircle2Icon, CircleSlashIcon, ShieldAlertIcon, TriangleAlertIcon } from 'lucide-react';
import { useTranslation } from 'react-i18next';
import { classifyError, errorDetail } from '@/components/patterns';
import { Badge } from '@/components/ui/badge';
import { Dialog, DialogContent, DialogDescription, DialogHeader, DialogTitle } from '@/components/ui/dialog';
import type { VerifyReport } from './templates/template-api';

/**
 * Result of "Check" (`POST /tasks/actions`, `type: verify`): the engine returns the column
 * schema of each task and the frameworks able to run the DAG — or rejects it naming
 * the faulty task (400, engine message, displayed as is as a technical DETAIL).
 *
 * Permission refusal (403: `/lowcode/execute`), interpreter switched off (501): stated plainly and translated,
 * never the backend's English `message`; a 501 is not an error (neutral tone, no alert).
 */
export type VerifyOutcome = { kind: 'report'; report: VerifyReport } | { kind: 'failure'; error: unknown };

export function VerifyDialog({ outcome, onClose }: { outcome: VerifyOutcome | null; onClose: () => void }) {
  const { t } = useTranslation();
  return (
    <Dialog open={outcome !== null} onOpenChange={(open) => !open && onClose()}>
      <DialogContent className="sm:max-w-xl" data-testid="editor-verify-dialog">
        {outcome?.kind === 'report' ? (
          <Report report={outcome.report} />
        ) : outcome?.kind === 'failure' ? (
          <Failure error={outcome.error} />
        ) : (
          <DialogHeader>
            <DialogTitle>{t('gallery.verify.title')}</DialogTitle>
          </DialogHeader>
        )}
      </DialogContent>
    </Dialog>
  );
}

function Report({ report }: { report: VerifyReport }) {
  const { t } = useTranslation();
  const tasks = Object.entries(report.schemas);
  return (
    <>
      <DialogHeader>
        <DialogTitle className="flex items-center gap-2">
          <CheckCircle2Icon className="size-4 text-success-text" aria-hidden />
          {t('gallery.verify.valid')}
        </DialogTitle>
        <DialogDescription>{t('gallery.verify.validHelp')}</DialogDescription>
      </DialogHeader>
      <div className="space-y-2" data-testid="editor-verify-frameworks">
        <p className="text-caption text-muted-foreground uppercase">{t('gallery.verify.frameworks')}</p>
        <div className="flex flex-wrap gap-1.5">
          {report.frameworks.length === 0 ? (
            <span className="text-control text-muted-foreground">{t('gallery.verify.noFramework')}</span>
          ) : (
            report.frameworks.map((framework) => (
              <Badge key={framework} variant="success" className="font-mono">
                {framework}
              </Badge>
            ))
          )}
        </div>
      </div>
      <div className="space-y-2">
        <p className="text-caption text-muted-foreground uppercase">{t('gallery.verify.schemas')}</p>
        <dl className="max-h-72 divide-y overflow-auto rounded-lg border" data-testid="editor-verify-schemas">
          {tasks.map(([task, columns]) => (
            <div key={task} className="grid gap-1 px-3 py-2 sm:grid-cols-[9rem_1fr]">
              <dt className="font-mono text-xs text-foreground">{task}</dt>
              <dd className="flex flex-wrap gap-1">
                {columns.length === 0 ? (
                  <span className="text-2xs text-muted-foreground">—</span>
                ) : (
                  columns.map((column) => (
                    <span
                      key={column.name}
                      className="rounded-md bg-surface-2 px-1.5 py-0.5 font-mono text-2xs text-muted-foreground"
                    >
                      {column.name}:{column.type}
                    </span>
                  ))
                )}
              </dd>
            </div>
          ))}
        </dl>
      </div>
    </>
  );
}

function Failure({ error }: { error: unknown }) {
  const { t } = useTranslation();
  const kind = classifyError(error);
  if (kind === 'unavailable')
    return (
      <DialogHeader>
        <DialogTitle className="flex items-center gap-2">
          <CircleSlashIcon className="size-4 text-muted-foreground" aria-hidden />
          {t('patterns.states.unavailable.title')}
        </DialogTitle>
        <DialogDescription>{t('gallery.verify.unavailable')}</DialogDescription>
      </DialogHeader>
    );
  if (kind === 'forbidden')
    return (
      <DialogHeader>
        <DialogTitle className="flex items-center gap-2">
          <ShieldAlertIcon className="size-4 text-warning-text" aria-hidden />
          {t('patterns.states.forbidden.title')}
        </DialogTitle>
        <DialogDescription>{t('gallery.verify.forbidden')}</DialogDescription>
      </DialogHeader>
    );
  const detail = errorDetail(error);
  return (
    <>
      <DialogHeader>
        <DialogTitle className="flex items-center gap-2">
          <TriangleAlertIcon className="size-4 text-danger-text" aria-hidden />
          {t('gallery.verify.refused')}
        </DialogTitle>
        <DialogDescription>{t('gallery.verify.refusedHelp')}</DialogDescription>
      </DialogHeader>
      {detail && (
        <p
          className="rounded-lg border border-danger/30 bg-danger-subtle px-3 py-2 font-mono text-2xs text-danger-text"
          data-testid="editor-verify-detail"
        >
          {detail}
        </p>
      )}
    </>
  );
}
