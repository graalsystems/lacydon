// SPDX-License-Identifier: Apache-2.0
import { useTranslation } from 'react-i18next';
import type { ContractAssignmentRow } from '@/api/contract';
import { AgentBadge } from '@/components/patterns';
import { Badge } from '@/components/ui/badge';
import { EntityRef } from '@/features/references/entity-ref';
import { referenceKindOf } from '@/features/references/reference-kinds';

/**
 * Le principal d'une affectation : utilisateur, groupe, **identité** ou **client** (jeton machine,
 * donc agent MCP). C'est cette distinction qui allume le badge « Agent » de l'acte 7 dans les écrans
 * de gouvernance — le même badge que la liste des jobs.
 *
 * `client` (lot L4) : c'est le type que le RBAC du backend évalue pour un jeton `client_credentials`
 * (`AbstractRbacService.PRINCIPAL_TYPE_CLIENT`, mesuré au chantier 11 : `principal_type=client` →
 * 200). Une affectation `identity` est lue par `GET /identities/{id}/roles` mais n'ouvre aucun droit.
 * Avant ce lot, `asPrincipalType('client')` retombait sur `user` : un agent s'affichait
 * « Utilisateur » dans les écrans de gouvernance.
 */
export const PRINCIPAL_TYPES = ['user', 'group', 'identity', 'client'] as const;
export type PrincipalType = (typeof PRINCIPAL_TYPES)[number];
export const asPrincipalType = (value: unknown): PrincipalType =>
  PRINCIPAL_TYPES.find((type) => type === value) ?? 'user';

export const RESOURCE_TYPES = ['tenant', 'project', 'job', 'workflow', 'secret'] as const;
export type KnownResourceType = (typeof RESOURCE_TYPES)[number];
export const asResourceType = (value: unknown): KnownResourceType | undefined =>
  RESOURCE_TYPES.find((type) => type === value);

/** Nom lisible : « Prénom Nom », sinon le login, sinon le nom de l'identité, sinon l'identifiant. */
export function principalName(row: ContractAssignmentRow, fallback: string): string {
  const principal = row.principal;
  if (!principal) return row.assignment?.principal_id ?? fallback;
  const full = [principal.firstname, principal.lastname]
    .filter((part): part is string => typeof part === 'string' && part.trim().length > 0)
    .join(' ');
  return full || principal.username || principal.name || principal.id || fallback;
}

/** Un jeton machine : identité (`identity`) ou client OAuth (`client`). */
const isMachinePrincipal = (type: PrincipalType): boolean => type === 'identity' || type === 'client';

export const isAgent = (row: ContractAssignmentRow): boolean =>
  isMachinePrincipal(asPrincipalType(row.assignment?.principal_type));

export function PrincipalCell({ row }: { row: ContractAssignmentRow }) {
  const { t } = useTranslation();
  const kind = asPrincipalType(row.assignment?.principal_type);
  const name = principalName(row, t('security.assignments.unknownPrincipal'));
  const secondary = row.principal?.email || row.principal?.username || row.principal?.description || '';
  return (
    <span className="inline-flex min-w-0 items-center gap-2" data-principal-type={kind}>
      <span className="min-w-0">
        <span className="block truncate font-medium text-foreground">{name}</span>
        {secondary && secondary !== name && (
          <span className="block max-w-64 truncate text-2xs text-muted-foreground">{secondary}</span>
        )}
      </span>
      {isMachinePrincipal(kind) ? (
        <AgentBadge client="mcp" />
      ) : (
        <Badge variant="secondary">{t(`security.assignments.principalTypes.${kind}`)}</Badge>
      )}
    </span>
  );
}

export function ResourceCell({
  tenantId,
  row,
  projectNames,
}: {
  tenantId: string;
  row: ContractAssignmentRow;
  projectNames: ReadonlyMap<string, string>;
}) {
  const { t } = useTranslation();
  const type = asResourceType(row.assignment?.resource_type);
  const id = row.assignment?.resource_id ?? '';
  const label = type === 'project' ? (projectNames.get(id) ?? id) : id;
  // Un objet qui a sa page (projet, job, secret…) : son nom et un lien ; le tenant garde son identifiant.
  const kind = referenceKindOf(row.assignment?.resource_type);
  return (
    <span className="inline-flex min-w-0 items-center gap-2">
      <Badge variant="secondary">
        {type ? t(`security.assignments.resourceTypes.${type}`) : (row.assignment?.resource_type ?? '—')}
      </Badge>
      {kind && id ? (
        <EntityRef tenantId={tenantId} kind={kind} id={id} className="max-w-56 truncate" />
      ) : (
        <span className="max-w-56 truncate font-mono text-xs text-muted-foreground">{label}</span>
      )}
    </span>
  );
}
