// SPDX-License-Identifier: Apache-2.0
import { useTranslation } from 'react-i18next';
import { EntityRef } from './entity-ref';
import { referenceKindOf } from './reference-kinds';
import { resourceTypeLabel } from './resource-type-label';

/**
 * A resource named by its RBAC TYPE and its id (`resource_type` + `resource_id` of an
 * assignment, an audit row, a ticket): "Job · job-name", link included. A type with no
 * page in the console (`tenant`, `catalog`…) is named by `resourceTypeLabel` and keeps the id as is.
 */
export function ResourceRef({
  tenantId,
  type,
  id,
  projectId,
}: {
  tenantId: string;
  type: string | null | undefined;
  id: string | null | undefined;
  projectId?: string | null | undefined;
}) {
  const { t } = useTranslation();
  if (!type) return <span className="text-muted-foreground">—</span>;
  const kind = referenceKindOf(type);
  if (!kind)
    return (
      <span className="text-xs">
        <span className="text-muted-foreground">{resourceTypeLabel(t, type)}</span>
        {id && <span className="font-mono"> · {id}</span>}
      </span>
    );
  return (
    <span className="inline-flex min-w-0 items-baseline gap-1">
      <span className="text-muted-foreground">{t(`references.kinds.${kind}`)}</span>
      {id && (
        <>
          <span aria-hidden className="text-muted-foreground">
            ·
          </span>
          <EntityRef tenantId={tenantId} kind={kind} id={id} scope={{ projectId: projectId ?? undefined }} />
        </>
      )}
    </span>
  );
}
