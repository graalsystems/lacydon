// SPDX-License-Identifier: Apache-2.0
import { useQuery } from '@tanstack/react-query';
import { ArrowLeftIcon } from 'lucide-react';
import { useState } from 'react';
import { useTranslation } from 'react-i18next';
import {
  asPage,
  classifyError,
  errorDetail,
  ResourceListPage,
  ResourceState,
  type ListColumn,
} from '@/components/patterns';
import { Badge } from '@/components/ui/badge';
import { Button } from '@/components/ui/button';
import {
  streamInspectionQuery,
  type StreamMessage,
  type StreamPartition,
  type StreamTopic,
} from './stream-api';

/**
 * Une valeur de message TELLE QUE LA CONSOLE L'AFFICHE : du texte, jamais du HTML. Un JSON valide est
 * indenté ; tout le reste (JSON coupé à 4 Kio, texte, octets) reste tel quel. Le résultat n'est rendu
 * que comme texte d'un `<pre>` : React l'échappe.
 */
export function formatMessageValue(value: string | undefined): { text: string; json: boolean } {
  const raw = value ?? '';
  const trimmed = raw.trim();
  if (trimmed.startsWith('{') || trimmed.startsWith('[')) {
    try {
      return { text: JSON.stringify(JSON.parse(trimmed), null, 2), json: true };
    } catch {
      // Pas du JSON (ou coupé) : le texte brut.
    }
  }
  return { text: raw, json: false };
}

/**
 * « Explorer » un flux : `POST /streams/{id}/inspect` (lecture seule, sans groupe de consommateurs ni
 * offset validé). Les sujets, puis un sujet : ses partitions et ses derniers messages.
 */
export function StreamExploreTab({
  tenantId,
  streamId,
  running,
}: {
  tenantId: string;
  streamId: string;
  running: boolean;
}) {
  const { t } = useTranslation();
  const [topic, setTopic] = useState('');
  const inspection = useQuery({ ...streamInspectionQuery(tenantId, streamId, topic), enabled: running });

  if (!running)
    return (
      <p
        className="rounded-lg border bg-surface-2 px-3 py-2 text-control text-muted-foreground"
        data-testid="stream-explore-not-running"
      >
        {t('admin.streams.detail.explore.notRunning')}
      </p>
    );
  if (inspection.isPending) return <ResourceState kind="loading" rows={5} />;
  if (inspection.error)
    return (
      <div className="space-y-3">
        {topic ? (
          <Button variant="outline" onClick={() => setTopic('')} data-testid="stream-explore-back">
            <ArrowLeftIcon />
            {t('admin.streams.detail.explore.back')}
          </Button>
        ) : null}
        <ResourceState
          kind={classifyError(inspection.error)}
          detail={errorDetail(inspection.error)}
          error={inspection.error}
        />
      </div>
    );
  const data = inspection.data;

  if (!topic) {
    const columns: ListColumn<StreamTopic>[] = [
      {
        id: 'name',
        header: t('admin.streams.detail.explore.topicsColumns.name'),
        sortValue: (row) => row.name ?? '',
        cell: (row) => (
          <button
            type="button"
            className="font-mono text-xs font-medium text-foreground hover:text-signal-text hover:underline"
            aria-label={t('admin.streams.detail.explore.open', { name: row.name ?? '' })}
            onClick={() => setTopic(row.name ?? '')}
            data-testid="stream-topic-link"
          >
            {row.name}
          </button>
        ),
      },
      {
        id: 'partitions',
        header: t('admin.streams.detail.explore.topicsColumns.partitions'),
        align: 'end',
        className: 'tabular-nums',
        sortValue: (row) => row.partitions ?? 0,
        cell: (row) => <span className="text-muted-foreground">{row.partitions ?? '—'}</span>,
      },
    ];
    return (
      <ResourceListPage<StreamTopic>
        title={t('admin.streams.detail.explore.topicsTitle')}
        description={t('admin.streams.detail.explore.readOnly')}
        state={{ isPending: false, data: asPage(data?.topics ?? []) }}
        columns={columns}
        rowKey={(row) => row.name ?? ''}
        search={{ text: (row) => row.name ?? '' }}
        pagination={{ mode: 'client', size: 50 }}
        empty={{
          title: t('admin.streams.detail.explore.topicsEmpty.title'),
          description: t('admin.streams.detail.explore.topicsEmpty.description'),
        }}
        testId="stream-topics"
      />
    );
  }

  const partitionColumns: ListColumn<StreamPartition>[] = [
    {
      id: 'partition',
      header: t('admin.streams.detail.explore.partitionsColumns.partition'),
      cell: (row) => <span className="font-mono text-xs">{row.partition}</span>,
    },
    {
      id: 'begin',
      header: t('admin.streams.detail.explore.partitionsColumns.begin'),
      align: 'end',
      className: 'tabular-nums',
      cell: (row) => <span className="font-mono text-xs">{row.begin_offset ?? '—'}</span>,
    },
    {
      id: 'end',
      header: t('admin.streams.detail.explore.partitionsColumns.end'),
      align: 'end',
      className: 'tabular-nums',
      cell: (row) => <span className="font-mono text-xs">{row.end_offset ?? '—'}</span>,
    },
    {
      id: 'messages',
      header: t('admin.streams.detail.explore.partitionsColumns.messages'),
      align: 'end',
      className: 'tabular-nums',
      cell: (row) => <span className="text-muted-foreground">{row.messages ?? '—'}</span>,
    },
  ];
  const messageColumns: ListColumn<StreamMessage>[] = [
    {
      id: 'partition',
      header: t('admin.streams.detail.explore.messagesColumns.partition'),
      cell: (row) => <span className="font-mono text-xs">{row.partition ?? '—'}</span>,
    },
    {
      id: 'offset',
      header: t('admin.streams.detail.explore.messagesColumns.offset'),
      align: 'end',
      className: 'tabular-nums',
      sortValue: (row) => row.offset ?? -1,
      cell: (row) => <span className="font-mono text-xs">{row.offset ?? '—'}</span>,
    },
    {
      id: 'time',
      header: t('admin.streams.detail.explore.messagesColumns.time'),
      className: 'whitespace-nowrap',
      sortValue: (row) => row.timestamp ?? '',
      cell: (row) => <span className="font-mono text-xs text-muted-foreground">{row.timestamp ?? '—'}</span>,
    },
    {
      id: 'key',
      header: t('admin.streams.detail.explore.messagesColumns.key'),
      cell: (row) => <span className="font-mono text-xs break-all">{row.key ?? '—'}</span>,
    },
    {
      id: 'value',
      header: t('admin.streams.detail.explore.messagesColumns.value'),
      cell: (row) => {
        const { text } = formatMessageValue(row.value);
        return (
          <div className="space-y-1">
            <pre
              className="max-h-48 max-w-xl overflow-auto font-mono text-xs break-all whitespace-pre-wrap"
              data-testid="stream-message-value"
            >
              {text}
            </pre>
            {row.value_truncated ? (
              <Badge variant="warning">
                {t('admin.streams.detail.explore.valueTruncated', { size: row.value_size ?? 0 })}
              </Badge>
            ) : null}
          </div>
        );
      },
    },
  ];
  const messages = data?.messages ?? [];
  return (
    <div className="space-y-6" data-testid="stream-topic">
      <div className="flex flex-wrap items-center gap-3">
        <Button variant="outline" onClick={() => setTopic('')} data-testid="stream-explore-back">
          <ArrowLeftIcon />
          {t('admin.streams.detail.explore.back')}
        </Button>
        <span className="font-mono text-xs">{topic}</span>
      </div>
      <ResourceListPage<StreamPartition>
        title={t('admin.streams.detail.explore.partitionsTitle', { topic })}
        state={{ isPending: false, data: asPage(data?.partitions ?? []) }}
        columns={partitionColumns}
        rowKey={(row) => String(row.partition)}
        pagination={{ mode: 'client', size: 50 }}
        testId="stream-partitions"
      />
      <ResourceListPage<StreamMessage>
        title={t('admin.streams.detail.explore.messagesTitle', { topic })}
        meta={
          <span
            className="inline-flex items-center gap-2 text-2xs text-muted-foreground"
            data-testid="stream-messages-meta"
          >
            {t('admin.streams.detail.explore.messagesMeta', {
              count: messages.length,
              ms: data?.elapsed_ms ?? 0,
            })}
            {data?.truncated ? (
              <Badge variant="warning">{t('admin.streams.detail.explore.more')}</Badge>
            ) : null}
          </span>
        }
        state={{ isPending: false, data: asPage(messages) }}
        columns={messageColumns}
        rowKey={(row) => row.id ?? `${row.partition}-${row.offset}`}
        pagination={{ mode: 'client', size: 50 }}
        empty={{
          title: t('admin.streams.detail.explore.messagesEmpty.title'),
          description: t('admin.streams.detail.explore.messagesEmpty.description'),
        }}
        testId="stream-messages"
      />
    </div>
  );
}
