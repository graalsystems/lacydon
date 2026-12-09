// SPDX-License-Identifier: Apache-2.0
import { useTranslation } from 'react-i18next';
import { EntityRef } from './entity-ref';
import { referenceKindOf } from './reference-kinds';

/**
 * Une ressource nommée par son TYPE RBAC et son identifiant (`resource_type` + `resource_id` d'une
 * affectation, d'une ligne d'audit, d'un ticket) : « Job · nom-du-job », lien compris. Un type sans
 * page dans la console (`tenant`, `catalog`…) garde son libellé brut et l'identifiant tel quel.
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
      <span className="font-mono text-xs">
        {type}
        {id ? ` · ${id}` : ''}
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
