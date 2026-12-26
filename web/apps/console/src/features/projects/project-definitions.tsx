// SPDX-License-Identifier: Apache-2.0
/**
 * Export and import of the definitions of a project (ADR 0137), in its settings. The export says what
 * it leaves out before it downloads; the import shows the plan before it writes, and writes exactly
 * that plan (its digest is sent back).
 */
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import { DownloadIcon, PlayIcon, SearchCheckIcon } from 'lucide-react';
import { useState } from 'react';
import { useTranslation } from 'react-i18next';
import { toast } from 'sonner';
import { Can, classifyError, errorDetail } from '@/components/patterns';
import { Badge } from '@/components/ui/badge';
import { Button } from '@/components/ui/button';
import { Checkbox } from '@/components/ui/checkbox';
import { Input } from '@/components/ui/input';
import { Label } from '@/components/ui/label';
import { referenceWords } from './definition-references';
import {
  applyImport,
  exportArchive,
  exportSummary,
  planImport,
  type ImportField,
  type ImportPlan,
  type ImportResult,
} from './project-definitions-api';

function save(blob: Blob, name: string) {
  const url = URL.createObjectURL(blob);
  const link = document.createElement('a');
  link.href = url;
  link.download = name;
  link.click();
  URL.revokeObjectURL(url);
}

/** An accented letter keeps its letter (`Entrepôt` → `Entrepot`); anything else a file name may not take, a dash. */
const archiveName = (project: string) => {
  const safe = project
    .normalize('NFD')
    .replace(/\p{M}/gu, '')
    .replace(/[^A-Za-z0-9._-]+/gu, '-');
  return `${safe}-definitions.zip`;
};

const counted = (counts: Record<string, number> | undefined) => Object.entries(counts ?? {});

/** Longer than this, a value is cut until the person asks for all of it. */
const VALUE_CUT = 200;

/** The words of a word of the API (`secret_value`, `job`, `not found`); the word itself when it has none. */
function useWords() {
  const { t, i18n } = useTranslation();
  return (group: 'kind' | 'kinds' | 'reasons', word: string) => {
    const key = `projectDefinitions.${group}.${word.replaceAll(' ', '_')}`;
    return i18n.exists(key) ? t(key as 'projectDefinitions.title') : word;
  };
}

export function ProjectDefinitionsSection({
  tenantId,
  projectId,
  name,
}: {
  tenantId: string;
  projectId: string;
  name: string;
}) {
  const { t } = useTranslation();
  return (
    <section
      aria-labelledby="project-definitions-title"
      className="space-y-5 rounded-xl border bg-surface-1 px-4 py-4"
      data-testid="project-definitions"
    >
      <div className="space-y-1">
        <h2 id="project-definitions-title" className="text-body font-semibold text-foreground">
          {t('projectDefinitions.title')}
        </h2>
        <p className="text-control text-muted-foreground">{t('projectDefinitions.description')}</p>
      </div>
      <Export tenantId={tenantId} projectId={projectId} name={name} />
      <Import projectId={projectId} />
    </section>
  );
}

function Export({ tenantId, projectId, name }: { tenantId: string; projectId: string; name: string }) {
  const { t } = useTranslation();
  const [open, setOpen] = useState(false);
  const summary = useQuery({
    queryKey: [tenantId, 'project-export', projectId],
    queryFn: ({ signal }) => exportSummary(projectId, signal),
    enabled: open,
    gcTime: 0,
  });
  const download = useMutation({
    mutationFn: () => exportArchive(projectId),
    onSuccess: (blob) => save(blob, archiveName(name)),
    onError: (error) =>
      toast.error(t('projectDefinitions.export.failed'), { description: errorDetail(error) }),
  });

  return (
    <div className="space-y-2">
      <h3 className="text-caption text-muted-foreground uppercase">{t('projectDefinitions.export.title')}</h3>
      {!open && (
        <Button variant="outline" onClick={() => setOpen(true)} data-testid="project-export-open">
          <SearchCheckIcon />
          {t('projectDefinitions.export.prepare')}
        </Button>
      )}
      {open && summary.isPending && (
        <p className="text-control text-muted-foreground">{t('common.loading')}</p>
      )}
      {summary.error && (
        <p className="text-control text-destructive" role="alert">
          {errorDetail(summary.error) ?? t(`projectDefinitions.export.failed`)}
        </p>
      )}
      {summary.data && (
        <div className="space-y-2 text-control" data-testid="project-export-summary">
          <Counts title={t('projectDefinitions.export.holds')} counts={summary.data.counts} />
          <Counts title={t('projectDefinitions.export.leftOut')} counts={summary.data.left_out} />
          {(summary.data.requires ?? []).length > 0 && (
            <div>
              <p className="font-medium">{t('projectDefinitions.export.requires')}</p>
              <ul className="list-disc pl-5" data-testid="project-export-requires">
                {(summary.data.requires ?? []).map((reference) => (
                  <li key={reference} className="break-words">
                    {referenceWords(t, reference)}
                  </li>
                ))}
              </ul>
            </div>
          )}
          <p className="text-muted-foreground" data-testid="project-export-warning">
            {t('projectDefinitions.export.warning')}
          </p>
          <Button
            variant="outline"
            disabled={download.isPending}
            onClick={() => download.mutate()}
            data-testid="project-export-download"
          >
            <DownloadIcon />
            {t('projectDefinitions.export.download')}
          </Button>
        </div>
      )}
    </div>
  );
}

function Counts({ title, counts }: { title: string; counts: Record<string, number> | undefined }) {
  const { t } = useTranslation();
  const words = useWords();
  return (
    <div>
      <p className="font-medium">{title}</p>
      {counted(counts).length === 0 ? (
        <p className="text-muted-foreground">{t('projectDefinitions.export.nothing')}</p>
      ) : (
        <ul className="list-disc pl-5">
          {counted(counts).map(([kind, total]) => (
            <li key={kind}>{t('projectDefinitions.count', { what: words('kinds', kind), total })}</li>
          ))}
        </ul>
      )}
    </div>
  );
}

function Import({ projectId }: { projectId: string }) {
  const { t } = useTranslation();
  const queryClient = useQueryClient();
  const [archive, setArchive] = useState<File | undefined>();
  const [startSchedules, setStartSchedules] = useState(false);
  const plan = useMutation({
    mutationFn: ({ file, start }: { file: File; start: boolean }) => planImport(projectId, file, start),
  });
  const apply = useMutation({
    mutationFn: ({ file, start, digest }: { file: File; start: boolean; digest: string }) =>
      applyImport(projectId, file, start, digest),
    // What was written is read by many screens: all of them read again when they are next opened.
    onSettled: () => queryClient.invalidateQueries({ refetchType: 'none' }),
  });
  // Another file or another choice makes the plan that was read stale.
  const reset = () => {
    plan.reset();
    apply.reset();
  };
  const readPlan = (file: File) => {
    // What a previous import wrote no longer says anything about the plan that comes.
    apply.reset();
    plan.mutate({ file, start: startSchedules });
  };
  const changes = plan.data?.changes.filter((change) => change.action !== 'unchanged') ?? [];
  const failure = plan.error ?? apply.error;

  return (
    <Can permission="/project/edit" resource={{ type: 'project', id: projectId }} mode="hide">
      <div className="space-y-3" data-testid="project-import">
        <h3 className="text-caption text-muted-foreground uppercase">
          {t('projectDefinitions.import.title')}
        </h3>
        <div className="space-y-1.5">
          <Label htmlFor="project-import-file">{t('projectDefinitions.import.file')}</Label>
          <Input
            id="project-import-file"
            type="file"
            accept=".zip,application/zip"
            data-testid="project-import-file"
            onChange={(event) => {
              setArchive(event.target.files?.[0]);
              reset();
            }}
          />
        </div>
        <Label className="flex items-center gap-2 font-normal">
          <Checkbox
            checked={startSchedules}
            data-testid="project-import-start"
            onCheckedChange={(checked) => {
              setStartSchedules(checked === true);
              reset();
            }}
          />
          {t('projectDefinitions.import.startSchedules')}
        </Label>
        <Button
          variant="outline"
          disabled={!archive || plan.isPending || apply.isPending}
          onClick={() => archive && readPlan(archive)}
          data-testid="project-import-plan"
        >
          <SearchCheckIcon />
          {t('projectDefinitions.import.readPlan')}
        </Button>
        {failure && (
          <p className="text-control text-destructive" role="alert" data-testid="project-import-error">
            {errorDetail(failure) ?? t(`patterns.states.${classifyError(failure)}.title`)}
          </p>
        )}
        {plan.data && !apply.data && <Plan plan={plan.data} />}
        {plan.data && !apply.data && changes.length > 0 && (
          <Button
            disabled={!plan.data.applicable || apply.isPending}
            onClick={() =>
              archive && apply.mutate({ file: archive, start: startSchedules, digest: plan.data.digest })
            }
            data-testid="project-import-apply"
          >
            <PlayIcon />
            {t('projectDefinitions.import.apply', { count: changes.length })}
          </Button>
        )}
        {apply.data && <Result result={apply.data} />}
      </div>
    </Can>
  );
}

function Plan({ plan }: { plan: ImportPlan }) {
  const { t } = useTranslation();
  const words = useWords();
  const unchanged = plan.changes.filter((change) => change.action === 'unchanged').length;
  return (
    <div className="space-y-2 text-control" data-testid="project-import-report">
      {(plan.missing ?? []).length > 0 && (
        <div role="alert">
          <p className="font-medium text-destructive">{t('projectDefinitions.import.missing')}</p>
          <ul className="list-disc pl-5">
            {(plan.missing ?? []).map((missing) => (
              <li key={missing.reference}>
                <span className="break-words">{referenceWords(t, missing.reference)}</span> —{' '}
                {words('reasons', missing.reason)} ({(missing.cited_by ?? []).join(', ')})
              </li>
            ))}
          </ul>
        </div>
      )}
      <ul className="space-y-1">
        {plan.changes
          .filter((change) => change.action !== 'unchanged')
          .map((change) => (
            <li key={`${change.kind}/${change.name}`} className="flex flex-wrap items-center gap-2">
              <Badge variant={change.action === 'create' ? 'secondary' : 'outline'}>
                {t(`projectDefinitions.import.actions.${change.action}`)}
              </Badge>
              <span>{words('kind', change.kind)}</span>
              <span className="font-mono break-all">{change.name}</span>
              {change.action === 'update' && (
                <span className="font-mono text-xs break-all text-muted-foreground">
                  {(change.fields ?? []).map((field) => field.path).join(' ')}
                </span>
              )}
              {change.schedule_held_back && (
                <span className="text-xs text-muted-foreground">
                  {t('projectDefinitions.import.heldBack')}
                </span>
              )}
              {change.action === 'update' && <Values fields={change.fields ?? []} />}
            </li>
          ))}
      </ul>
      {unchanged > 0 && (
        <p className="text-muted-foreground">
          {t('projectDefinitions.import.unchanged', { count: unchanged })}
        </p>
      )}
    </div>
  );
}

/** What an update changes, field by field: closed until asked for. */
function Values({ fields }: { fields: ImportField[] }) {
  const { t } = useTranslation();
  return (
    <details className="basis-full" data-testid="project-import-values">
      <summary className="cursor-pointer text-xs text-muted-foreground">
        {t('projectDefinitions.import.values')}
      </summary>
      <dl className="mt-1 space-y-2 border-l pl-3">
        {fields.map((field) => (
          <div key={field.path}>
            <dt className="font-mono text-xs break-all">{field.path}</dt>
            <dd className="grid gap-2 md:grid-cols-2">
              <Value label={t('projectDefinitions.import.before')} value={field.before} />
              <Value label={t('projectDefinitions.import.after')} value={field.after} />
            </dd>
          </div>
        ))}
      </dl>
    </details>
  );
}

function Value({ label, value }: { label: string; value: unknown }) {
  const { t } = useTranslation();
  const [all, setAll] = useState(false);
  const text =
    value === undefined
      ? t('projectDefinitions.import.absent')
      : typeof value === 'string'
        ? value
        : JSON.stringify(value, null, 2);
  const long = text.length > VALUE_CUT;
  return (
    <div className="min-w-0">
      <p className="text-caption text-muted-foreground uppercase">{label}</p>
      <pre className="max-h-64 overflow-auto font-mono text-xs break-all whitespace-pre-wrap">
        {long && !all ? `${text.slice(0, VALUE_CUT)}…` : text}
      </pre>
      {long && (
        <Button variant="link" size="sm" className="h-auto p-0" onClick={() => setAll(!all)}>
          {t(`projectDefinitions.import.${all ? 'less' : 'more'}`)}
        </Button>
      )}
    </div>
  );
}

function Result({ result }: { result: ImportResult }) {
  const { t } = useTranslation();
  const words = useWords();
  return (
    <div className="space-y-2 text-control" data-testid="project-import-result">
      <p className={result.complete ? 'font-medium' : 'font-medium text-destructive'} role="status">
        {t(`projectDefinitions.import.${result.complete ? 'done' : 'stopped'}`)}
      </p>
      <ul className="space-y-1">
        {result.items
          .filter((item) => item.outcome !== 'unchanged')
          .map((item) => (
            <li key={`${item.kind}/${item.name}`} className="flex flex-wrap items-center gap-2">
              <Badge variant="outline">{t(`projectDefinitions.import.outcomes.${item.outcome}`)}</Badge>
              <span>{words('kind', item.kind)}</span>
              <span className="font-mono break-all">{item.name}</span>
              {item.error && <span className="text-destructive">{item.error}</span>}
            </li>
          ))}
      </ul>
    </div>
  );
}
