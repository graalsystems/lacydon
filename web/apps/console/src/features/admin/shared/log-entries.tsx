// SPDX-License-Identifier: Apache-2.0
import { useQuery, type QueryKey, type UseQueryOptions } from '@tanstack/react-query';
import { useMemo } from 'react';
import { useTranslation } from 'react-i18next';
import { classifyError, errorDetail, LogViewer, ResourceState } from '@/components/patterns';
import { toLogLines, type ContractLogEntry } from './log-lines';

/**
 * Onglet « Journal » d'une ressource du lot L5 (espace de travail, endpoint, construction de
 * runtime) : même `LogViewer` que le détail d'un run, états du pattern (chargement, vide, 501).
 */
export function LogEntriesTab<TKey extends QueryKey>({
  query,
  empty,
  testId,
}: {
  query: UseQueryOptions<ContractLogEntry[], Error, ContractLogEntry[], TKey>;
  empty: string;
  testId: string;
}) {
  const { i18n } = useTranslation();
  const logs = useQuery(query);
  const lines = useMemo(() => toLogLines(logs.data ?? [], i18n.language), [logs.data, i18n.language]);
  if (logs.isPending) return <ResourceState kind="loading" rows={4} />;
  if (logs.error)
    return (
      <ResourceState kind={classifyError(logs.error)} detail={errorDetail(logs.error)} error={logs.error} />
    );
  if (lines.length === 0) return <ResourceState kind="empty" description={empty} />;
  return (
    <div className="flex h-[28rem] min-h-0 flex-col" data-testid={testId}>
      <LogViewer lines={lines} defaultFollow={false} className="min-h-0 flex-1" />
    </div>
  );
}
