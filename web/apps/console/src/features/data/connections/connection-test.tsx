// SPDX-License-Identifier: Apache-2.0
import { useMutation, useQueryClient } from '@tanstack/react-query';
import { CheckIcon, KeyRoundIcon, PlugZapIcon, XIcon } from 'lucide-react';
import { useState } from 'react';
import { useTranslation } from 'react-i18next';
import { toast } from 'sonner';
import { Can, errorDetail, missingDriver, ResourceState } from '@/components/patterns';
import { Badge } from '@/components/ui/badge';
import { Button } from '@/components/ui/button';
import { DefinitionList, DefinitionRow } from '../definition';
import {
  connectionKeys,
  pinHostKey,
  testConnection,
  type ConnectionTestResult,
  type ContractConnection,
} from './connection-api';

/**
 * "Test" a connection: `POST …/test`, which connects from graal-api with the bound secret and reads
 * nothing. A failure is a RESULT (`ok: false`, fixed message), not an error.
 *
 * SFTP without a pinned fingerprint: the server stops after the key exchange, WITHOUT authenticating, and
 * returns the observed fingerprint (`host_key`). The screen shows it and offers to pin it
 * (`PATCH add /host_key`); a fingerprint that differs from the pinned one is never pinned from here —
 * it may be an interception, it is up to the server's administrator to decide.
 */
export function ConnectionTestTab({
  tenantId,
  projectId,
  connection,
}: {
  tenantId: string;
  projectId: string;
  connection: ContractConnection;
}) {
  const { t } = useTranslation();
  const queryClient = useQueryClient();
  const [result, setResult] = useState<ConnectionTestResult | undefined>();
  const id = connection.id ?? '';
  const guard = { permission: '/project/edit', resource: { type: 'project', id: projectId } };

  const test = useMutation({
    mutationFn: () => testConnection(projectId, id),
    onSuccess: setResult,
    onError: (error) =>
      toast.error(missingDriver(t, error) ?? errorDetail(error) ?? t('connections.test.failed')),
  });
  const pin = useMutation({
    mutationFn: (hostKey: string) => pinHostKey(projectId, id, hostKey),
    onSuccess: async () => {
      toast.success(t('connections.test.pinned'));
      setResult(undefined);
      await queryClient.invalidateQueries({ queryKey: connectionKeys.connection(tenantId, projectId, id) });
      await queryClient.invalidateQueries({ queryKey: connectionKeys.all(tenantId, projectId) });
    },
    onError: (error) => toast.error(errorDetail(error) ?? t('connections.test.failed')),
  });

  const observed = connection.type === 'sftp' ? result?.host_key : undefined;
  const mismatch = Boolean(observed && connection.host_key && observed !== connection.host_key);

  return (
    <div className="max-w-3xl space-y-4" data-testid="connection-test">
      <div className="flex flex-wrap items-center justify-between gap-3">
        <p className="text-control text-muted-foreground">{t('connections.test.hint')}</p>
        <Can {...guard} mode="disable">
          <Button onClick={() => test.mutate()} disabled={test.isPending} data-testid="connection-test-run">
            <PlugZapIcon />
            {test.isPending ? t('connections.test.running') : t('connections.test.run')}
          </Button>
        </Can>
      </div>
      {result ? (
        <DefinitionList testId="connection-test-result">
          <DefinitionRow label={t('connections.test.status')}>
            {result.ok ? (
              <Badge variant="success" data-status="ok">
                <CheckIcon aria-hidden />
                {t('connections.test.ok')}
              </Badge>
            ) : (
              <Badge variant="destructive" data-status="failed">
                <XIcon aria-hidden />
                {t('connections.test.failed')}
              </Badge>
            )}
          </DefinitionRow>
          <DefinitionRow label={t('connections.test.latency')}>
            <span className="font-mono text-xs tabular-nums">
              {typeof result.latency_ms === 'number'
                ? t('connections.test.latencyValue', { ms: result.latency_ms })
                : '—'}
            </span>
          </DefinitionRow>
          <DefinitionRow label={t('connections.test.server')}>
            <span className="font-mono text-xs">{result.server ?? '—'}</span>
          </DefinitionRow>
          <DefinitionRow label={t('connections.test.message')}>
            <span className="font-mono text-xs">{result.message ?? '—'}</span>
          </DefinitionRow>
        </DefinitionList>
      ) : (
        <ResourceState kind="empty" title={t('connections.test.idle')} />
      )}
      {observed && (
        <div className="space-y-3 rounded-xl border p-4" data-testid="connection-host-key-observed">
          <p className="inline-flex items-center gap-2 text-caption text-muted-foreground uppercase">
            <KeyRoundIcon className="size-3.5" aria-hidden />
            {t('connections.test.observedKey')}
          </p>
          <p className="font-mono text-xs break-all text-foreground">{observed}</p>
          {mismatch ? (
            <p className="text-control text-danger-text" data-testid="connection-host-key-mismatch">
              {t('connections.test.mismatch', { pinned: connection.host_key ?? '' })}
            </p>
          ) : (
            <>
              <p className="text-control text-muted-foreground">{t('connections.test.pinHint')}</p>
              <Can {...guard} mode="disable">
                <Button
                  variant="outline"
                  onClick={() => pin.mutate(observed)}
                  disabled={pin.isPending}
                  data-testid="connection-host-key-pin"
                >
                  <KeyRoundIcon />
                  {t('connections.test.pin')}
                </Button>
              </Can>
            </>
          )}
        </div>
      )}
    </div>
  );
}
