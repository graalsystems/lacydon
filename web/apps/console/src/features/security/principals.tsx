// SPDX-License-Identifier: Apache-2.0
import { useTranslation } from 'react-i18next';
import type { ContractAssignmentRow } from '@/api/contract';
import { AgentBadge } from '@/components/patterns';
import { Badge } from '@/components/ui/badge';
import { EntityRef } from '@/features/references/entity-ref';
import { referenceKindOf } from '@/features/references/reference-kinds';

/**
 * The principal of an assignment: user, group, **identity** or **client** (machine token,
 * hence MCP agent). This distinction is what lights the "Agent" badge of act 7 in the governance
 * screens — the same badge as the job list.
 *
 * `client` (lot L4): this is the type the backend RBAC evaluates for a `client_credentials` token
 * (`AbstractRbacService.PRINCIPAL_TYPE_CLIENT`, measured in workstream 11: `principal_type=client` →
 * 200). An `identity` assignment is read by `GET /identities/{id}/roles` but grants no permission.
 * Before this lot, `asPrincipalType('client')` fell back to `user`: an agent showed up as
 * "User" in the governance screens.
 */
export const PRINCIPAL_TYPES = ['user', 'group', 'identity', 'client'] as const;
export type PrincipalType = (typeof PRINCIPAL_TYPES)[number];
export const asPrincipalType = (value: unknown): PrincipalType =>
  PRINCIPAL_TYPES.find((type) => type === value) ?? 'user';

export const RESOURCE_TYPES = ['tenant', 'project', 'job', 'workflow', 'secret', 'catalog'] as const;
export type KnownResourceType = (typeof RESOURCE_TYPES)[number];
export const asResourceType = (value: unknown): KnownResourceType | undefined =>
  RESOURCE_TYPES.find((type) => type === value);

/** Readable name: "First Last", otherwise the login, otherwise the identity name, otherwise the id. */
export function principalName(row: ContractAssignmentRow, fallback: string): string {
  const principal = row.principal;
  if (!principal) return row.assignment?.principal_id ?? fallback;
  const full = [principal.firstname, principal.lastname]
    .filter((part): part is string => typeof part === 'string' && part.trim().length > 0)
    .join(' ');
  return full || principal.username || principal.name || principal.id || fallback;
}

/** A machine token: identity (`identity`) or OAuth client (`client`). */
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
  // An object that has its page (project, job, secret…): its name and a link; the tenant keeps its id.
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
