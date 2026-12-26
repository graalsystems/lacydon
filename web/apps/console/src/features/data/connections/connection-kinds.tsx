// SPDX-License-Identifier: Apache-2.0
import { useQuery } from '@tanstack/react-query';
import { TriangleAlertIcon } from 'lucide-react';
import { useTranslation } from 'react-i18next';
import { connectionKindsQuery } from './connection-api';
import { kindNote } from './kind-fields';

/** On a connection of a declared kind: the kind is gone, its driver is missing, or it was never verified. */
export function DatabaseKindNotice({ tenantId, kind }: { tenantId: string; kind: string }) {
  const { t } = useTranslation();
  const kinds = useQuery(connectionKindsQuery(tenantId));
  if (!kinds.data) return null;
  const declared = kinds.data.find((entry) => entry.id === kind);
  const notice = declared ? kindNote(t, declared) : t('connections.kinds.unknown', { kind });
  if (!notice) return null;
  return (
    <p
      className="flex items-start gap-2 text-xs text-warning-text"
      role="status"
      data-testid="connection-kind-notice"
    >
      <TriangleAlertIcon className="mt-0.5 size-3.5 shrink-0" aria-hidden />
      <span className="whitespace-pre-line">{notice}</span>
    </p>
  );
}
