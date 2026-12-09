// SPDX-License-Identifier: Apache-2.0
/**
 * Écran « Importer d'Oozie » (ADR 0105, lot H5) : coller `workflow.xml`, le coordinateur et `job.properties`, déposer
 * les scripts (HiveQL, shell), nommer les jars déjà en bibliothèques ; « Essai à blanc » montre ce qui serait créé et ce
 * qui ne se traduit pas, « Appliquer » crée ou met à jour (par nom) les jobs puis le workflow.
 */
import { useMutation, useQuery } from '@tanstack/react-query';
import { Link } from '@tanstack/react-router';
import { FileUpIcon, PlayIcon, SearchCheckIcon } from 'lucide-react';
import { useState, type ChangeEvent } from 'react';
import { useTranslation } from 'react-i18next';
import { identitiesQuery, instanceTypesQuery } from '@/api/queries';
import { Badge } from '@/components/ui/badge';
import { Button } from '@/components/ui/button';
import { Card, CardContent, CardHeader, CardTitle } from '@/components/ui/card';
import { Input } from '@/components/ui/input';
import { Label } from '@/components/ui/label';
import { Select, SelectContent, SelectItem, SelectTrigger, SelectValue } from '@/components/ui/select';
import { Textarea } from '@/components/ui/textarea';
import {
  importBody,
  importOozie,
  parseProperties,
  parseRewrites,
  type OozieImportReport,
} from './oozie-import';

const MAX_FILE_BYTES = 256 * 1024;

export function OozieImportPage({ tenantId, projectId }: { tenantId: string; projectId: string }) {
  const { t } = useTranslation();
  const instanceTypes = useQuery(instanceTypesQuery(tenantId));
  const identities = useQuery(identitiesQuery(tenantId));
  const [identityId, setIdentityId] = useState('');
  const [workflowXml, setWorkflowXml] = useState('');
  const [coordinatorXml, setCoordinatorXml] = useState('');
  const [properties, setProperties] = useState('');
  const [libraries, setLibraries] = useState('');
  const [rewrites, setRewrites] = useState('');
  const [namePrefix, setNamePrefix] = useState('');
  const [instanceType, setInstanceType] = useState('');
  const [files, setFiles] = useState<Record<string, string>>({});
  const [fileError, setFileError] = useState<string | undefined>();

  const parsedProperties = parseProperties(properties);
  const parsedLibraries = parseProperties(libraries);
  const parsedRewrites = parseRewrites(rewrites);
  const invalid = [
    ...parsedProperties.invalid.map((line) =>
      t('workflows.oozie.invalidLine', { field: 'job.properties', line }),
    ),
    ...parsedLibraries.invalid.map((line) =>
      t('workflows.oozie.invalidLine', { field: t('workflows.oozie.libraries'), line }),
    ),
    ...parsedRewrites.invalid.map((line) =>
      t('workflows.oozie.invalidLine', { field: t('workflows.oozie.rewrites'), line }),
    ),
  ];

  const run = useMutation({
    mutationFn: (dryRun: boolean) =>
      importOozie(
        projectId,
        importBody({
          workflowXml,
          coordinatorXml,
          properties: parsedProperties.values,
          files,
          libraries: parsedLibraries.values,
          rewrites: parsedRewrites.values,
          namePrefix,
          instanceType,
          identityId,
          dryRun,
        }),
      ),
  });

  const onFiles = async (event: ChangeEvent<HTMLInputElement>) => {
    const selected = Array.from(event.target.files ?? []);
    const next: Record<string, string> = { ...files };
    for (const file of selected) {
      if (file.size > MAX_FILE_BYTES) {
        setFileError(t('workflows.oozie.fileTooLarge', { name: file.name }));
        return;
      }
      next[file.name] = await file.text();
    }
    setFileError(undefined);
    setFiles(next);
  };

  const ready = workflowXml.trim() !== '' && invalid.length === 0;
  return (
    <div className="space-y-4" data-testid="oozie-import">
      <p className="text-control text-muted-foreground">{t('workflows.oozie.intro')}</p>
      <div className="grid gap-4 lg:grid-cols-2">
        <Field id="oozie-workflow" label="workflow.xml" required>
          <Textarea
            id="oozie-workflow"
            rows={12}
            className="font-mono text-xs"
            value={workflowXml}
            onChange={(e) => setWorkflowXml(e.target.value)}
            data-testid="oozie-workflow"
          />
        </Field>
        <Field id="oozie-coordinator" label="coordinator.xml" hint={t('workflows.oozie.coordinatorHint')}>
          <Textarea
            id="oozie-coordinator"
            rows={12}
            className="font-mono text-xs"
            value={coordinatorXml}
            onChange={(e) => setCoordinatorXml(e.target.value)}
          />
        </Field>
        <Field id="oozie-properties" label="job.properties" hint={t('workflows.oozie.propertiesHint')}>
          <Textarea
            id="oozie-properties"
            rows={6}
            className="font-mono text-xs"
            value={properties}
            onChange={(e) => setProperties(e.target.value)}
            data-testid="oozie-properties"
          />
        </Field>
        <Field
          id="oozie-libraries"
          label={t('workflows.oozie.libraries')}
          hint={t('workflows.oozie.librariesHint')}
        >
          <Textarea
            id="oozie-libraries"
            rows={6}
            className="font-mono text-xs"
            value={libraries}
            onChange={(e) => setLibraries(e.target.value)}
          />
        </Field>
        <Field
          id="oozie-rewrites"
          label={t('workflows.oozie.rewrites')}
          hint={t('workflows.oozie.rewritesHint')}
        >
          <Textarea
            id="oozie-rewrites"
            rows={4}
            className="font-mono text-xs"
            value={rewrites}
            onChange={(e) => setRewrites(e.target.value)}
          />
        </Field>
        <div className="space-y-4">
          <Field id="oozie-files" label={t('workflows.oozie.files')} hint={t('workflows.oozie.filesHint')}>
            <Input id="oozie-files" type="file" multiple onChange={(e) => void onFiles(e)} />
            {Object.keys(files).length > 0 && (
              <p className="text-xs text-muted-foreground">{Object.keys(files).sort().join(', ')}</p>
            )}
            {fileError && <p className="text-xs text-destructive">{fileError}</p>}
          </Field>
          <Field id="oozie-prefix" label={t('workflows.oozie.namePrefix')}>
            <Input id="oozie-prefix" value={namePrefix} onChange={(e) => setNamePrefix(e.target.value)} />
          </Field>
          <Field
            id="oozie-instance"
            label={t('workflows.oozie.instanceType')}
            hint={t('workflows.oozie.instanceTypeHint')}
          >
            <Select value={instanceType} onValueChange={setInstanceType}>
              <SelectTrigger id="oozie-instance" className="w-full">
                <SelectValue placeholder={t('workflows.oozie.instanceTypePlaceholder')} />
              </SelectTrigger>
              <SelectContent>
                {(instanceTypes.data ?? [])
                  .filter((item): item is typeof item & { id: string } => Boolean(item.id))
                  .map((item) => (
                    <SelectItem key={item.id} value={item.id}>
                      {item.id}
                    </SelectItem>
                  ))}
              </SelectContent>
            </Select>
          </Field>
          <Field
            id="oozie-identity"
            label={t('workflows.oozie.identity')}
            hint={t('workflows.oozie.identityHint')}
          >
            <Select value={identityId} onValueChange={setIdentityId}>
              <SelectTrigger id="oozie-identity" className="w-full">
                <SelectValue placeholder={t('workflows.oozie.identityPlaceholder')} />
              </SelectTrigger>
              <SelectContent>
                {(identities.data ?? [])
                  .filter(
                    (item): item is typeof item & { id: string } => Boolean(item.id) && item.locked !== true,
                  )
                  .map((item) => (
                    <SelectItem key={item.id} value={item.id}>
                      {item.name ?? item.id}
                    </SelectItem>
                  ))}
              </SelectContent>
            </Select>
          </Field>
        </div>
      </div>
      {invalid.length > 0 && (
        <ul className="text-control text-destructive" data-testid="oozie-invalid">
          {invalid.map((message) => (
            <li key={message}>{message}</li>
          ))}
        </ul>
      )}
      <div className="flex flex-wrap gap-2">
        <Button
          variant="outline"
          disabled={!ready || run.isPending}
          onClick={() => run.mutate(true)}
          data-testid="oozie-dry-run"
        >
          <SearchCheckIcon />
          {t('workflows.oozie.dryRun')}
        </Button>
        <Button
          disabled={!ready || instanceType === '' || identityId === '' || run.isPending}
          onClick={() => run.mutate(false)}
          data-testid="oozie-apply"
        >
          <PlayIcon />
          {t('workflows.oozie.apply')}
        </Button>
      </div>
      {run.isError && (
        <p className="text-control text-destructive" role="alert" data-testid="oozie-error">
          {run.error instanceof Error ? run.error.message : t('workflows.oozie.failed')}
        </p>
      )}
      {run.data && <Report report={run.data} tenantId={tenantId} projectId={projectId} />}
    </div>
  );
}

function Field({
  id,
  label,
  hint,
  required,
  children,
}: {
  id: string;
  label: string;
  hint?: string;
  required?: boolean;
  children: React.ReactNode;
}) {
  return (
    <div className="space-y-1.5">
      <Label htmlFor={id}>
        {label}
        {required && <span className="text-destructive"> *</span>}
      </Label>
      {children}
      {hint && <p className="text-xs text-muted-foreground">{hint}</p>}
    </div>
  );
}

function Report({
  report,
  tenantId,
  projectId,
}: {
  report: OozieImportReport;
  tenantId: string;
  projectId: string;
}) {
  const { t } = useTranslation();
  return (
    <Card data-testid="oozie-report">
      <CardHeader>
        <CardTitle className="flex items-center gap-2">
          <FileUpIcon className="size-4" />
          {report.dry_run ? t('workflows.oozie.reportDryRun') : t('workflows.oozie.reportApplied')}
          <Badge variant="outline">
            {t('workflows.oozie.translated', {
              translated: report.translated_actions ?? 0,
              actions: report.actions ?? 0,
            })}
          </Badge>
        </CardTitle>
      </CardHeader>
      <CardContent className="space-y-3 text-control">
        {report.workflow?.name && (
          <p>
            {t('workflows.oozie.workflow')}{' '}
            {report.workflow.id ? (
              <Link
                to="/$tenant/projects/$projectId/workflows/$workflowId"
                params={{ tenant: tenantId, projectId, workflowId: report.workflow.id }}
                search={{ tab: 'summary' }}
                className="font-mono underline"
              >
                {report.workflow.name}
              </Link>
            ) : (
              <span className="font-mono">{report.workflow.name}</span>
            )}
            {report.schedule && (
              <span className="text-muted-foreground">
                {' '}
                · {t('workflows.oozie.schedule', { cron: report.schedule, timezone: report.timezone ?? '' })}
              </span>
            )}
          </p>
        )}
        {(report.jobs ?? []).length > 0 && (
          <ul className="space-y-1" data-testid="oozie-report-jobs">
            {(report.jobs ?? []).map((job) => (
              <li key={job.name} className="flex items-center gap-2">
                <Badge variant="secondary">{job.type}</Badge>
                <span className="font-mono">{job.name}</span>
                <span className="text-muted-foreground">← {job.node}</span>
                {job.created !== undefined && (
                  <span className="text-xs text-muted-foreground">
                    {job.created ? t('workflows.oozie.created') : t('workflows.oozie.updated')}
                  </span>
                )}
              </li>
            ))}
          </ul>
        )}
        {(report.untranslated ?? []).length > 0 && (
          <div>
            <p className="font-medium">{t('workflows.oozie.untranslated')}</p>
            <ul className="list-disc space-y-1 pl-5" data-testid="oozie-report-untranslated">
              {(report.untranslated ?? []).map((u, index) => (
                <li key={`${u.node ?? ''}-${u.type ?? ''}-${index}`}>
                  <span className="font-mono">{u.node}</span> ({u.type}) — {u.reason}
                </li>
              ))}
            </ul>
          </div>
        )}
        {(report.missing ?? []).length > 0 && (
          <p>{t('workflows.oozie.missing', { names: (report.missing ?? []).join(', ') })}</p>
        )}
        {(report.unresolved ?? []).length > 0 && (
          <p className="font-mono text-xs">
            {t('workflows.oozie.unresolved', { names: (report.unresolved ?? []).join(' ') })}
          </p>
        )}
      </CardContent>
    </Card>
  );
}
