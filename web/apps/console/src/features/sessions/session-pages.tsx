// SPDX-License-Identifier: Apache-2.0
import { ApiError } from '@graal/api';
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import { useNavigate } from '@tanstack/react-router';
import { PlayIcon, PlusIcon, Trash2Icon } from 'lucide-react';
import { useState } from 'react';
import { useTranslation } from 'react-i18next';
import { toast } from 'sonner';
import { z } from 'zod';
import {
  Can,
  classifyError,
  errorDetail,
  PageHeader,
  ResourceForm,
  ResourceListPage,
  ResourceState,
  type FieldSpec,
  type FormValues,
  type ListColumn,
} from '@/components/patterns';
import { infrastructuresQuery, instanceTypesQuery, projectsQuery } from '@/api/queries';
import { Button } from '@/components/ui/button';
import { CodeBlock } from '@/components/ui/code-block';
import { Spinner } from '@/components/ui/spinner';
import { Textarea } from '@/components/ui/textarea';
import { ResourceStatusBadge } from '@/features/admin/shared/status';
import { DefinitionList, DefinitionRow } from '@/features/data/definition';
import { ConfirmDialog } from '@/features/security/confirm-dialog';
import { formatRelative } from '@/lib/format';
import {
  createSession,
  deleteSession,
  isStarting,
  renderOutput,
  runCell,
  sessionHref,
  sessionKeys,
  sessionQuery,
  sessionsHref,
  sessionsQuery,
  type ContractSession,
  type SessionInput,
  type SessionResult,
} from './session-api';
import { EntityRef } from '@/features/references/entity-ref';

/** Créer une session, c'est créer un espace de travail (`/workspace/create` sur le locataire). */
const CREATE_PERMISSION = '/workspace/create';

/**
 * Sessions interactives — liste (ADR 0042 §5). Un tableau nu au contrat : pagination en mémoire.
 * L'état affiché est celui du pod de l'espace `kernel` qui porte la session.
 */
export function SessionsPage({ tenantId }: { tenantId: string }) {
  const { t, i18n } = useTranslation();
  const sessions = useQuery(sessionsQuery(tenantId));
  const now = new Date();
  const columns: ListColumn<ContractSession>[] = [
    {
      id: 'name',
      header: t('sessions.columns.name'),
      sortValue: (session) => session.name ?? '',
      cell: (session) => <span className="font-mono text-xs">{session.name ?? session.id}</span>,
    },
    { id: 'kernel', header: t('sessions.columns.kernel'), cell: (session) => session.kernel ?? '—' },
    {
      id: 'project',
      header: t('sessions.columns.project'),
      cell: (session) => <EntityRef tenantId={tenantId} kind="project" id={session.project_id} />,
    },
    {
      id: 'used',
      header: t('sessions.columns.used'),
      align: 'end',
      sortValue: (session) => session.last_time_used ?? '',
      cell: (session) => (
        <span className="text-muted-foreground">
          {session.last_time_used
            ? formatRelative(new Date(session.last_time_used), now, i18n.language)
            : '—'}
        </span>
      ),
    },
  ];
  return (
    <ResourceListPage<ContractSession>
      title={t('sessions.title')}
      description={t('sessions.subtitle')}
      state={{
        isPending: sessions.isPending,
        error: sessions.error,
        data: sessions.data
          ? {
              items: sessions.data,
              total: sessions.data.length,
              page: 0,
              size: sessions.data.length,
              pages: 1,
            }
          : undefined,
      }}
      columns={columns}
      rowKey={(session) => session.id ?? ''}
      rowHref={(session) => (session.id ? sessionHref(tenantId, session.id) : undefined)}
      search={{
        placeholder: t('sessions.searchPlaceholder'),
        text: (session) => `${session.name ?? ''} ${session.project_id ?? ''}`,
      }}
      defaultSort={{ columnId: 'used', direction: 'desc' }}
      pagination={{ mode: 'client', size: 20 }}
      primaryAction={{
        label: t('sessions.new'),
        icon: PlusIcon,
        to: `${sessionsHref(tenantId)}/new`,
        permission: CREATE_PERMISSION,
        resource: { type: 'tenant', id: tenantId },
      }}
      empty={{ title: t('sessions.empty.title'), description: t('sessions.empty.description') }}
      testId="sessions-list"
    />
  );
}

const text = (value: unknown) => (typeof value === 'string' ? value.trim() : '');
const required = z.custom<string>((value) => text(value) !== '', 'required');
const sessionSchema = z.object({
  workspace_name: required.refine((value) => text(value).length <= 128, 'tooLong'),
  infrastructure_id: required,
  instance_type: required,
  project_id: z.unknown().optional(),
  kernel: z.custom<string>(
    (value) => text(value) === '' || /^[A-Za-z0-9._-]{1,64}$/u.test(text(value)),
    'invalid',
  ),
});

/** Les valeurs du formulaire → les paramètres de `POST /sessions` ; « aucun projet » n'est jamais envoyé. */
export function toSessionInput(values: FormValues): SessionInput {
  const project = text(values['project_id']);
  const kernel = text(values['kernel']);
  return {
    workspace_name: text(values['workspace_name']),
    infrastructure_id: text(values['infrastructure_id']),
    instance_type: text(values['instance_type']),
    ...(project && project !== 'none' ? { project_id: project } : {}),
    ...(kernel ? { kernel } : {}),
  };
}

/** Nouvelle session : un espace `kernel` est créé et démarré ; le noyau répond ~1 min plus tard. */
export function SessionCreatePage({ tenantId, initialCode }: { tenantId: string; initialCode?: string }) {
  const { t } = useTranslation();
  const navigate = useNavigate();
  const queryClient = useQueryClient();
  const infrastructures = useQuery(infrastructuresQuery(tenantId));
  const instanceTypes = useQuery(instanceTypesQuery(tenantId));
  const projects = useQuery(projectsQuery(tenantId));
  const create = useMutation({
    mutationFn: (input: SessionInput) => createSession(input),
    onSuccess: async (created) => {
      toast.success(t('sessions.created', { name: created.name ?? '' }));
      await queryClient.invalidateQueries({ queryKey: sessionKeys.all(tenantId) });
      // Le code venu du catalogue (`?code=`) suit la session créée : il préremplit sa première cellule.
      await navigate({
        to: created.id ? sessionHref(tenantId, created.id) : sessionsHref(tenantId),
        ...(created.id && initialCode ? { search: { code: initialCode } } : {}),
      });
    },
  });
  const pending = infrastructures.isPending || instanceTypes.isPending || projects.isPending;
  const failure = infrastructures.error ?? instanceTypes.error;
  const infraOptions = (infrastructures.data ?? [])
    .filter((item) => item.id)
    .map((item) => ({ value: item.id as string, label: item.name ?? (item.id as string) }));
  const typeOptions = (instanceTypes.data ?? [])
    .filter((item) => item.id)
    .map((item) => ({ value: item.id as string, label: item.id as string }));
  const projectOptions = [
    { value: 'none', label: t('sessions.fields.noProject') },
    ...(projects.data?.items ?? [])
      .filter((item) => item.id)
      .map((item) => ({ value: item.id as string, label: item.name ?? (item.id as string) })),
  ];
  const fields: FieldSpec[] = [
    {
      name: 'workspace_name',
      kind: 'text',
      label: t('sessions.fields.name'),
      required: true,
      placeholder: 'exploration',
    },
    {
      name: 'kernel',
      kind: 'text',
      label: t('sessions.fields.kernel'),
      description: t('sessions.fields.kernelHelp'),
      placeholder: 'python3',
    },
    {
      name: 'infrastructure_id',
      kind: 'select',
      label: t('sessions.fields.infrastructure'),
      required: true,
      options: infraOptions,
    },
    {
      name: 'instance_type',
      kind: 'select',
      label: t('sessions.fields.instanceType'),
      required: true,
      options: typeOptions,
    },
    {
      name: 'project_id',
      kind: 'select',
      label: t('sessions.fields.project'),
      description: t('sessions.fields.projectHelp'),
      options: projectOptions,
      wide: true,
    },
  ];
  return (
    <div className="mx-auto max-w-3xl space-y-6 px-6 py-5">
      <PageHeader title={t('sessions.newTitle')} description={t('sessions.newSubtitle')} />
      {pending ? (
        <ResourceState kind="loading" rows={3} />
      ) : failure ? (
        <ResourceState kind={classifyError(failure)} detail={errorDetail(failure)} error={failure} />
      ) : (
        <ResourceForm
          mode="create"
          schema={sessionSchema}
          fields={fields}
          initialValues={{
            workspace_name: '',
            kernel: '',
            infrastructure_id: infraOptions[0]?.value ?? '',
            instance_type: typeOptions[0]?.value ?? '',
            project_id: 'none',
          }}
          toPayload={(values) => toSessionInput(values)}
          onCreate={(payload) => create.mutateAsync(payload as SessionInput)}
          onCancel={() => void navigate({ to: sessionsHref(tenantId) })}
          permission={{ permission: CREATE_PERMISSION, resource: { type: 'tenant', id: tenantId } }}
          testId="session-form"
        />
      )}
    </div>
  );
}

type Cell = { code: string; result?: SessionResult; error?: string };

/** Une sortie de cellule, en texte : flux, résultat ou erreur (jamais de HTML de noyau). */
function CellOutputs({ cell }: { cell: Cell }) {
  const { t } = useTranslation();
  if (cell.error) return <p className="text-control text-danger-text">{cell.error}</p>;
  if (!cell.result) return <Spinner />;
  const outputs = (cell.result.outputs ?? []).map(renderOutput).filter((output) => output.text !== '');
  return (
    <div className="space-y-2">
      {outputs.length === 0 ? (
        <p className="text-control text-muted-foreground">{t('sessions.cell.noOutput')}</p>
      ) : (
        outputs.map((output, index) => (
          <CodeBlock
            key={index}
            code={output.text}
            label={t(`sessions.cell.kinds.${output.kind}`)}
            wrap
            maxHeight="max-h-80"
            className={output.kind === 'error' || output.kind === 'stderr' ? 'border-danger' : undefined}
          />
        ))
      )}
      <p className="font-mono text-2xs text-muted-foreground">
        {t('sessions.cell.meta', {
          status: cell.result.status ?? '?',
          count: cell.result.execution_count ?? 0,
          duration: cell.result.duration_ms ?? 0,
        })}
      </p>
    </div>
  );
}

/**
 * Détail d'une session : son état, et des cellules exécutées dans le noyau (l'état Python survit
 * d'une cellule à l'autre). Exécuter exige d'OUVRIR l'espace de la session (`/workspace/edit`, ou
 * `/project/edit` sur son projet) : un refus revient en 403 et s'affiche sous la cellule. 503 : le
 * noyau démarre encore.
 */
export function SessionDetailPage({
  tenantId,
  sessionId,
  initialCode,
}: {
  tenantId: string;
  sessionId: string;
  /** Cellule préremplie (`?code=`), jamais exécutée sans un clic. */
  initialCode?: string;
}) {
  const { t } = useTranslation();
  const navigate = useNavigate();
  const queryClient = useQueryClient();
  const session = useQuery(sessionQuery(tenantId, sessionId));
  const [code, setCode] = useState(initialCode ?? '');
  const [cells, setCells] = useState<Cell[]>([]);
  const [confirm, setConfirm] = useState(false);

  const run = useMutation({
    mutationFn: (source: string) => runCell(sessionId, source),
    onMutate: (source) => setCells((current) => [...current, { code: source }]),
    onSuccess: (result, source) =>
      setCells((current) =>
        current.map((cell, index) =>
          index === current.length - 1 && cell.code === source ? { ...cell, result } : cell,
        ),
      ),
    onError: (error) =>
      setCells((current) =>
        current.map((cell, index) =>
          index === current.length - 1
            ? {
                ...cell,
                error:
                  error instanceof ApiError && error.status === 503
                    ? t('sessions.cell.starting')
                    : t('sessions.cell.failed', { detail: errorDetail(error) ?? '' }),
              }
            : cell,
        ),
      ),
  });
  const remove = useMutation({
    mutationFn: () => deleteSession(sessionId),
    onSuccess: async () => {
      toast.success(t('sessions.deleted', { name: session.data?.name ?? sessionId }));
      // La session n'existe plus : sa lecture ne doit pas être rejouée (404), seule la liste l'est.
      queryClient.removeQueries({ queryKey: sessionKeys.one(tenantId, sessionId) });
      await navigate({ to: sessionsHref(tenantId) });
      await queryClient.invalidateQueries({ queryKey: sessionKeys.all(tenantId), exact: true });
    },
    onError: (error) => toast.error(t('sessions.deleteFailed', { detail: errorDetail(error) ?? '' })),
  });

  if (session.isPending) return <ResourceState kind="loading" rows={4} />;
  if (session.error)
    return (
      <ResourceState
        kind={classifyError(session.error)}
        detail={errorDetail(session.error)}
        error={session.error}
      />
    );
  const data = session.data;
  const starting = isStarting(data?.status);

  return (
    <div className="mx-auto max-w-5xl space-y-6 px-6 py-5" data-testid="session-detail">
      <PageHeader
        title={data?.name ?? sessionId}
        description={t('sessions.detailSubtitle', { kernel: data?.kernel ?? 'python3' })}
        actions={
          <Can
            permission="/workspace/delete"
            resource={{ type: 'workspace', id: data?.workspace_id ?? '' }}
            mode="disable"
          >
            <Button
              variant="outline"
              className="text-danger-text"
              onClick={() => setConfirm(true)}
              data-testid="session-delete"
            >
              <Trash2Icon />
              {t('sessions.delete')}
            </Button>
          </Can>
        }
      />
      <DefinitionList>
        <DefinitionRow label={t('sessions.columns.status')}>
          <ResourceStatusBadge status={data?.status} />
        </DefinitionRow>
        <DefinitionRow label={t('sessions.columns.kernel')}>{data?.kernel ?? '—'}</DefinitionRow>
        <DefinitionRow label={t('sessions.columns.project')}>
          <EntityRef tenantId={tenantId} kind="project" id={data?.project_id} />
        </DefinitionRow>
        <DefinitionRow label={t('sessions.columns.workspace')}>
          <EntityRef tenantId={tenantId} kind="workspace" id={data?.workspace_id} />
        </DefinitionRow>
      </DefinitionList>

      <section className="space-y-4" aria-label={t('sessions.cell.title')}>
        {cells.map((cell, index) => (
          <div
            key={index}
            className="space-y-2 rounded-xl border bg-surface-1 p-3"
            data-testid="session-cell"
          >
            <CodeBlock code={cell.code} label={t('sessions.cell.input', { index: index + 1 })} />
            <CellOutputs cell={cell} />
          </div>
        ))}
        <div className="space-y-2">
          <Textarea
            value={code}
            onChange={(event) => setCode(event.target.value)}
            rows={6}
            spellCheck={false}
            className="font-mono text-xs"
            placeholder={t('sessions.cell.placeholder')}
            aria-label={t('sessions.cell.code')}
            data-testid="session-code"
            onKeyDown={(event) => {
              if (
                event.key === 'Enter' &&
                (event.metaKey || event.ctrlKey) &&
                code.trim() &&
                !run.isPending
              ) {
                event.preventDefault();
                run.mutate(code);
              }
            }}
          />
          <div className="flex items-center gap-3">
            <Button
              onClick={() => run.mutate(code)}
              disabled={!code.trim() || run.isPending}
              data-testid="session-run"
            >
              {run.isPending ? <Spinner /> : <PlayIcon />}
              {t('sessions.cell.run')}
            </Button>
            <span className="text-control text-muted-foreground">
              {starting ? t('sessions.cell.startingHint') : t('sessions.cell.hint')}
            </span>
          </div>
        </div>
      </section>

      <ConfirmDialog
        open={confirm}
        onOpenChange={setConfirm}
        title={t('sessions.delete')}
        description={t('sessions.confirmDelete', { name: data?.name ?? sessionId })}
        confirmLabel={t('sessions.delete')}
        pending={remove.isPending}
        onConfirm={() => remove.mutate()}
        testId="session-delete-confirm"
      />
    </div>
  );
}
