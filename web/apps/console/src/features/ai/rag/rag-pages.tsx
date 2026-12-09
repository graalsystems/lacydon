// SPDX-License-Identifier: Apache-2.0
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import { useNavigate } from '@tanstack/react-router';
import { DatabaseIcon, FilePlus2Icon, PlusIcon, Trash2Icon, UploadIcon, XIcon } from 'lucide-react';
import { useRef, useState } from 'react';
import { useTranslation } from 'react-i18next';
import { toast } from 'sonner';
import {
  asPage,
  Can,
  PageHeader,
  ResourceDetailPage,
  ResourceForm,
  ResourceListPage,
  type DetailTab,
  type ListColumn,
} from '@/components/patterns';
import { Badge } from '@/components/ui/badge';
import { Button } from '@/components/ui/button';
import { Spinner } from '@/components/ui/spinner';
import { DefinitionList, DefinitionRow } from '@/features/data/definition';
import { ConfirmDialog } from '@/features/security/confirm-dialog';
import { aiHref, asIndexTab, type IndexTab } from '../ai-href';
import {
  askDefaults,
  askFields,
  askSchema,
  indexDefaults,
  indexFields,
  indexSchema,
  tableDocumentFields,
  tableDocumentSchema,
  textDocumentFields,
  textDocumentSchema,
  toIndexPayload,
  toTableDocumentPayload,
  toTextDocumentPayload,
} from '../ai-forms';
import { AiProblem, aiProblemText } from '../ai-problem';
import { Count, Mono, When } from '../ai-ui';
import {
  addRagText,
  askRagIndex,
  createRagIndex,
  deleteRagDocument,
  deleteRagIndex,
  indexRagTable,
  queryRagIndex,
  RAG_FILE_ACCEPT,
  RAG_FILE_MAX_BYTES,
  ragDocumentsQuery,
  ragIndexesQuery,
  ragIndexQuery,
  ragKeys,
  uploadRagFile,
  type RagAnswer,
  type RagDocument,
  type RagHit,
  type RagIndex,
  type RagIndexInput,
  type RagTableInput,
  type RagTextInput,
} from './rag-api';
import { HitCard, RagAnswerView } from './rag-answer';
import { DeleteAction } from '@/features/access/delete-action';

/**
 * Assistant documentaire d'un projet (lot L08, ADR 0080 §4) : index, documents (texte, fichier,
 * table d'un entrepôt), recherche par similarité et conversation sourcée. Droits sur le PROJET :
 * `/rag/read` (lire, chercher, converser), `/rag/write` (documents), `/rag/admin` (index).
 */
const on = (projectId: string) => ({ type: 'project', id: projectId });

export function AssistantPage({ tenantId, projectId }: { tenantId: string; projectId: string }) {
  const { t } = useTranslation();
  const indexes = useQuery(ragIndexesQuery(tenantId, projectId));
  const columns: ListColumn<RagIndex>[] = [
    {
      id: 'name',
      header: t('ai.rag.columns.name'),
      sortValue: (index) => index.name,
      cell: (index) => (
        <span className="inline-flex flex-col">
          <span className="font-medium text-foreground">{index.name}</span>
          {index.description && (
            <span className="max-w-96 truncate text-2xs text-muted-foreground">{index.description}</span>
          )}
        </span>
      ),
    },
    {
      id: 'documents',
      header: t('ai.rag.columns.documents'),
      align: 'end',
      sortValue: (index) => index.document_count ?? 0,
      cell: (index) => <Count value={index.document_count} />,
    },
    {
      id: 'chunks',
      header: t('ai.rag.columns.chunks'),
      align: 'end',
      sortValue: (index) => index.chunk_count ?? 0,
      cell: (index) => <Count value={index.chunk_count} />,
    },
    {
      id: 'model',
      header: t('ai.rag.columns.embeddingModel'),
      cell: (index) => <Mono>{index.embedding_model ?? '—'}</Mono>,
    },
    {
      id: 'backend',
      header: t('ai.rag.columns.backend'),
      cell: (index) => (index.backend ? <Badge variant="secondary">{index.backend}</Badge> : '—'),
    },
    {
      id: 'updated',
      header: t('ai.common.updated'),
      sortValue: (index) => index.updated ?? '',
      cell: (index) => <When value={index.updated} />,
    },
  ];
  return (
    <ResourceListPage<RagIndex>
      title={t('ai.rag.title')}
      description={t('ai.rag.subtitle')}
      state={{ isPending: indexes.isPending, error: indexes.error, data: asPage(indexes.data) }}
      columns={columns}
      rowKey={(index) => index.id}
      rowHref={(index) => aiHref.index(tenantId, projectId, index.id)}
      search={{
        placeholder: t('ai.rag.searchPlaceholder'),
        text: (index) => `${index.name} ${index.description ?? ''}`,
      }}
      primaryAction={{
        label: t('ai.rag.new'),
        icon: PlusIcon,
        to: aiHref.newIndex(tenantId, projectId),
        permission: '/rag/admin',
        resource: on(projectId),
      }}
      empty={{ title: t('ai.rag.empty.title'), description: t('ai.rag.empty.description') }}
      testId="rag-indexes"
    />
  );
}

export function IndexCreatePage({ tenantId, projectId }: { tenantId: string; projectId: string }) {
  const { t } = useTranslation();
  const navigate = useNavigate();
  const queryClient = useQueryClient();
  return (
    <div className="mx-auto max-w-3xl space-y-6 px-6 py-5">
      <PageHeader title={t('ai.rag.newTitle')} description={t('ai.rag.newSubtitle')} />
      <ResourceForm
        mode="create"
        schema={indexSchema()}
        fields={indexFields(t)}
        initialValues={indexDefaults()}
        toPayload={(values) => toIndexPayload(projectId, values)}
        onCreate={async (payload) => {
          const created = await createRagIndex(payload as RagIndexInput);
          toast.success(t('ai.rag.created', { name: created.name }));
          await queryClient.invalidateQueries({ queryKey: ragKeys.indexes(tenantId, projectId) });
          await navigate({ to: aiHref.index(tenantId, projectId, created.id), search: { tab: 'documents' } });
        }}
        onCancel={() => void navigate({ to: aiHref.assistant(tenantId, projectId) })}
        permission={{ permission: '/rag/admin', resource: on(projectId) }}
        testId="rag-index-form"
      />
    </div>
  );
}

export function IndexDetailPage({
  tenantId,
  projectId,
  indexId,
  tab,
  onTabChange,
}: {
  tenantId: string;
  projectId: string;
  indexId: string;
  tab: IndexTab;
  onTabChange: (tab: IndexTab) => void;
}) {
  const { t } = useTranslation();
  const index = useQuery(ragIndexQuery(tenantId, indexId));
  const data = index.data;
  const tabs: DetailTab[] = [
    { id: 'chat', label: t('ai.rag.tabs.chat'), content: () => <ChatTab indexId={indexId} /> },
    { id: 'search', label: t('ai.rag.tabs.search'), content: () => <SearchTab indexId={indexId} /> },
    {
      id: 'documents',
      label: t('ai.rag.tabs.documents'),
      badge: data?.document_count ? (
        <span className="ml-1 font-mono text-2xs text-muted-foreground">{data.document_count}</span>
      ) : undefined,
      content: () => <DocumentsTab tenantId={tenantId} projectId={projectId} indexId={indexId} />,
    },
    {
      id: 'summary',
      label: t('ai.common.tabs.summary'),
      content: () =>
        data ? (
          <DefinitionList testId="rag-index-summary">
            <DefinitionRow label={t('ai.rag.columns.embeddingModel')}>
              <Mono>{data.embedding_model ?? '—'}</Mono>
            </DefinitionRow>
            <DefinitionRow label={t('ai.rag.fields.dimension')}>
              <Count value={data.dimension} />
            </DefinitionRow>
            <DefinitionRow label={t('ai.rag.columns.backend')}>{data.backend ?? '—'}</DefinitionRow>
            <DefinitionRow label={t('ai.rag.fields.chunkSize')}>
              <Count value={data.chunk_size} />
            </DefinitionRow>
            <DefinitionRow label={t('ai.rag.fields.chunkOverlap')}>
              <Count value={data.chunk_overlap} />
            </DefinitionRow>
            <DefinitionRow label={t('ai.rag.columns.chunks')}>
              <Count value={data.chunk_count} />
            </DefinitionRow>
            <DefinitionRow label={t('ai.common.created')}>
              <When value={data.created} />
            </DefinitionRow>
            <DefinitionRow label={t('ai.common.updated')}>
              <When value={data.updated} />
            </DefinitionRow>
          </DefinitionList>
        ) : null,
    },
  ];
  return (
    <ResourceDetailPage
      title={data?.name ?? indexId}
      description={data?.description || t('ai.rag.detailSubtitle')}
      status={<Badge variant="agent">{t('ai.rag.badge')}</Badge>}
      backTo={aiHref.assistant(tenantId, projectId)}
      backLabel={t('ai.rag.title')}
      state={{ isPending: index.isPending, error: index.error, found: !index.isSuccess || Boolean(data?.id) }}
      tabs={tabs}
      activeTab={tab}
      onTabChange={(next) => onTabChange(asIndexTab(next))}
      actions={
        data ? (
          <DeleteAction
            label={t('ai.rag.delete')}
            confirm={t('ai.rag.confirmDelete', { name: data.name })}
            deleted={t('ai.rag.deleted', { name: data.name })}
            permission="/rag/admin"
            resource={on(projectId)}
            remove={() => deleteRagIndex(indexId)}
            invalidate={[ragKeys.indexes(tenantId, projectId)]}
            backTo={aiHref.assistant(tenantId, projectId)}
            testId="rag-index-delete"
          />
        ) : undefined
      }
      testId="rag-index-detail"
    />
  );
}

type Turn = { id: number; question: string; answer?: RagAnswer; error?: unknown };

/**
 * Conversation : chaque question part seule (`POST …/chat`, sans historique : le contrat n'en porte
 * pas), la réponse s'affiche avec ses sources numérotées. Le fil reste dans l'écran, pas ailleurs.
 */
function ChatTab({ indexId }: { indexId: string }) {
  const { t } = useTranslation();
  const [turns, setTurns] = useState<Turn[]>([]);
  const [formKey, setFormKey] = useState(0);
  const next = useRef(0);
  return (
    <div className="max-w-4xl space-y-5" data-testid="rag-chat">
      <p className="text-2xs text-muted-foreground">{t('ai.rag.chat.hint')}</p>
      {turns.length > 0 && (
        <ol className="space-y-4" data-testid="rag-chat-turns">
          {turns.map((turn) => (
            <li key={turn.id} className="space-y-2">
              <p className="ml-auto w-fit max-w-[80%] rounded-xl bg-surface-2 px-3 py-2 text-control text-foreground">
                {turn.question}
              </p>
              <div className="rounded-xl border bg-surface-1 p-4">
                {turn.answer ? (
                  <RagAnswerView answer={turn.answer} testId={`rag-answer-${turn.id}`} />
                ) : turn.error ? (
                  <AiProblem error={turn.error} testId="rag-chat-error" />
                ) : (
                  <span className="inline-flex items-center gap-2 text-control text-muted-foreground">
                    <Spinner /> {t('ai.rag.chat.thinking')}
                  </span>
                )}
              </div>
            </li>
          ))}
        </ol>
      )}
      <ResourceForm
        key={formKey}
        mode="create"
        schema={askSchema()}
        fields={askFields(t, 'chat')}
        initialValues={askDefaults()}
        submitLabel={t('ai.rag.chat.ask')}
        onCreate={async (payload) => {
          const values = payload as { question: string; topK?: number };
          const id = next.current++;
          const question = values.question.trim();
          setTurns((current) => [...current, { id, question }]);
          setFormKey((key) => key + 1);
          try {
            const answer = await askRagIndex(indexId, {
              question,
              ...(values.topK ? { top_k: values.topK } : {}),
            });
            setTurns((current) => current.map((turn) => (turn.id === id ? { ...turn, answer } : turn)));
          } catch (error) {
            setTurns((current) => current.map((turn) => (turn.id === id ? { ...turn, error } : turn)));
          }
        }}
        testId="rag-chat-form"
      />
    </div>
  );
}

function SearchTab({ indexId }: { indexId: string }) {
  const { t } = useTranslation();
  const [hits, setHits] = useState<RagHit[] | undefined>();
  const [error, setError] = useState<unknown>();
  return (
    <div className="max-w-4xl space-y-5" data-testid="rag-search">
      <ResourceForm
        mode="create"
        schema={askSchema()}
        fields={askFields(t, 'search')}
        initialValues={askDefaults()}
        submitLabel={t('ai.rag.search.run')}
        onCreate={async (payload) => {
          const values = payload as { question: string; topK?: number };
          setError(undefined);
          try {
            setHits(
              await queryRagIndex(indexId, {
                query: values.question.trim(),
                ...(values.topK ? { top_k: values.topK } : {}),
              }),
            );
          } catch (failure) {
            setHits(undefined);
            setError(failure);
          }
        }}
        testId="rag-search-form"
      />
      {error !== undefined && <AiProblem error={error} testId="rag-search-error" />}
      {hits &&
        (hits.length === 0 ? (
          <p className="text-control text-muted-foreground">{t('ai.rag.search.none')}</p>
        ) : (
          <ol className="space-y-1.5" data-testid="rag-search-hits">
            {hits.map((hit, index) => (
              <HitCard key={hit.chunk_id ?? index} n={index + 1} hit={hit} testId={`rag-hit-${index + 1}`} />
            ))}
          </ol>
        ))}
    </div>
  );
}

type AddMode = 'text' | 'table' | undefined;

function DocumentsTab({
  tenantId,
  projectId,
  indexId,
}: {
  tenantId: string;
  projectId: string;
  indexId: string;
}) {
  const { t, i18n } = useTranslation();
  const queryClient = useQueryClient();
  const documents = useQuery(ragDocumentsQuery(tenantId, indexId));
  const [adding, setAdding] = useState<AddMode>();
  const [removing, setRemoving] = useState<RagDocument | undefined>();
  const input = useRef<HTMLInputElement>(null);
  const refresh = () =>
    Promise.all([
      queryClient.invalidateQueries({ queryKey: ragKeys.documents(tenantId, indexId) }),
      queryClient.invalidateQueries({ queryKey: ragKeys.index(tenantId, indexId) }),
      queryClient.invalidateQueries({ queryKey: ragKeys.indexes(tenantId, projectId) }),
    ]);
  const upload = useMutation({
    mutationFn: (file: File) => uploadRagFile(indexId, file),
    onSuccess: async (document) => {
      toast.success(t('ai.rag.documents.added', { title: document.title, count: document.chunk_count ?? 0 }));
      await refresh();
    },
    onError: (error) => toast.error(aiProblemText(t, error)),
  });
  const remove = useMutation({
    mutationFn: (document: RagDocument) => deleteRagDocument(indexId, document.id),
    onSuccess: async (_, document) => {
      toast.success(t('ai.rag.documents.removed', { title: document.title }));
      await refresh();
    },
    onError: (error) => toast.error(aiProblemText(t, error)),
  });
  const write = { permission: '/rag/write', resource: on(projectId) };
  const columns: ListColumn<RagDocument>[] = [
    {
      id: 'title',
      header: t('ai.rag.documents.columns.title'),
      sortValue: (document) => document.title,
      cell: (document) => (
        <span className="inline-flex flex-col">
          <span className="font-medium text-foreground">{document.title}</span>
          {document.source && (
            <span className="max-w-96 truncate font-mono text-2xs text-muted-foreground">
              {document.source}
            </span>
          )}
        </span>
      ),
    },
    {
      id: 'type',
      header: t('ai.rag.documents.columns.type'),
      cell: (document) => <Mono>{document.mime_type ?? '—'}</Mono>,
    },
    {
      id: 'size',
      header: t('ai.rag.documents.columns.size'),
      align: 'end',
      sortValue: (document) => document.size_bytes ?? 0,
      cell: (document) =>
        document.size_bytes === undefined ? (
          '—'
        ) : (
          <span className="font-mono text-xs">
            {new Intl.NumberFormat(i18n.language, {
              style: 'unit',
              unit: 'kilobyte',
              maximumFractionDigits: 1,
            }).format(document.size_bytes / 1024)}
          </span>
        ),
    },
    {
      id: 'chunks',
      header: t('ai.rag.columns.chunks'),
      align: 'end',
      sortValue: (document) => document.chunk_count ?? 0,
      cell: (document) => <Count value={document.chunk_count} />,
    },
    {
      id: 'created',
      header: t('ai.common.created'),
      sortValue: (document) => document.created ?? '',
      cell: (document) => <When value={document.created} />,
    },
  ];
  return (
    <div className="-mx-6 -mt-5 space-y-2">
      {adding && (
        <div className="px-6 pt-5">
          <section
            className="max-w-3xl space-y-3 rounded-xl border bg-surface-1 p-4"
            data-testid={`rag-add-${adding}`}
          >
            <div className="flex items-start justify-between gap-3">
              <div className="space-y-1">
                <h2 className="text-sm font-medium text-foreground">
                  {t(`ai.rag.documents.add.${adding}.title`)}
                </h2>
                <p className="text-2xs text-muted-foreground">{t(`ai.rag.documents.add.${adding}.hint`)}</p>
              </div>
              <Button
                variant="ghost"
                size="icon-sm"
                onClick={() => setAdding(undefined)}
                aria-label={t('common.close')}
              >
                <XIcon />
              </Button>
            </div>
            {adding === 'text' ? (
              <ResourceForm
                mode="create"
                schema={textDocumentSchema()}
                fields={textDocumentFields(t)}
                initialValues={{ title: '', source: '', content: '' }}
                toPayload={toTextDocumentPayload}
                submitLabel={t('ai.rag.documents.add.submit')}
                onCreate={async (payload) => {
                  const document = await addRagText(indexId, payload as RagTextInput);
                  toast.success(
                    t('ai.rag.documents.added', { title: document.title, count: document.chunk_count ?? 0 }),
                  );
                  setAdding(undefined);
                  await refresh();
                }}
                permission={write}
                testId="rag-text-form"
              />
            ) : (
              <ResourceForm
                mode="create"
                schema={tableDocumentSchema()}
                fields={tableDocumentFields(t)}
                initialValues={{ query: '', title: '', datawarehouseId: '', maxRows: 500 }}
                toPayload={toTableDocumentPayload}
                submitLabel={t('ai.rag.documents.add.submit')}
                onCreate={async (payload) => {
                  const document = await indexRagTable(indexId, payload as RagTableInput);
                  toast.success(
                    t('ai.rag.documents.added', { title: document.title, count: document.chunk_count ?? 0 }),
                  );
                  setAdding(undefined);
                  await refresh();
                }}
                permission={write}
                testId="rag-table-form"
              />
            )}
          </section>
        </div>
      )}
      <ResourceListPage<RagDocument>
        title={t('ai.rag.documents.title')}
        description={t('ai.rag.documents.subtitle')}
        state={{ isPending: documents.isPending, error: documents.error, data: asPage(documents.data) }}
        columns={columns}
        rowKey={(document) => document.id}
        rowActions={(document) => (
          <Can {...write} mode="disable">
            <Button
              variant="ghost"
              size="icon-sm"
              className="text-danger-text hover:text-danger-text"
              onClick={() => setRemoving(document)}
              aria-label={t('ai.rag.documents.removeLabel', { title: document.title })}
              data-testid="rag-document-delete"
            >
              <Trash2Icon />
            </Button>
          </Can>
        )}
        search={{
          placeholder: t('ai.rag.documents.searchPlaceholder'),
          text: (document) => `${document.title} ${document.source ?? ''}`,
        }}
        defaultSort={{ columnId: 'created', direction: 'desc' }}
        secondaryActions={
          <>
            <input
              ref={input}
              type="file"
              accept={RAG_FILE_ACCEPT}
              className="sr-only"
              aria-label={t('ai.rag.documents.add.fileInput')}
              data-testid="rag-file-input"
              onChange={(event) => {
                const file = event.target.files?.[0];
                event.target.value = '';
                if (!file) return;
                if (file.size > RAG_FILE_MAX_BYTES) {
                  toast.error(t('ai.rag.documents.add.tooLarge', { name: file.name }));
                  return;
                }
                upload.mutate(file);
              }}
            />
            <Can {...write} mode="disable">
              <Button
                variant="outline"
                size="sm"
                onClick={() => setAdding('text')}
                data-testid="rag-add-text-open"
              >
                <FilePlus2Icon />
                {t('ai.rag.documents.add.text.action')}
              </Button>
            </Can>
            <Can {...write} mode="disable">
              <Button
                variant="outline"
                size="sm"
                onClick={() => setAdding('table')}
                data-testid="rag-add-table-open"
              >
                <DatabaseIcon />
                {t('ai.rag.documents.add.table.action')}
              </Button>
            </Can>
            <Can {...write} mode="disable">
              <Button
                size="sm"
                onClick={() => input.current?.click()}
                disabled={upload.isPending}
                data-testid="rag-upload"
              >
                {upload.isPending ? <Spinner /> : <UploadIcon />}
                {t('ai.rag.documents.add.file')}
              </Button>
            </Can>
          </>
        }
        empty={{
          title: t('ai.rag.documents.empty.title'),
          description: t('ai.rag.documents.empty.description'),
        }}
        testId="rag-documents"
      />
      <ConfirmDialog
        open={removing !== undefined}
        onOpenChange={(open) => {
          if (!open) setRemoving(undefined);
        }}
        title={t('ai.rag.documents.remove')}
        description={t('ai.rag.documents.confirmRemove', { title: removing?.title ?? '' })}
        confirmLabel={t('ai.rag.documents.remove')}
        pending={remove.isPending}
        onConfirm={() => {
          if (removing) remove.mutate(removing, { onSettled: () => setRemoving(undefined) });
        }}
        testId="rag-document-delete-dialog"
      />
    </div>
  );
}
