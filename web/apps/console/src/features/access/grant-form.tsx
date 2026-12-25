// SPDX-License-Identifier: Apache-2.0
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import { useTranslation } from 'react-i18next';
import { toast } from 'sonner';
import { createAssignment } from '@/api/contract';
import { identitiesQuery, queryKeys, rolesQuery } from '@/api/queries';
import { ResourceForm, type FieldOption, type FormValues } from '@/components/patterns';
import { applicationsQuery, groupsQuery, membersQuery } from './access-api';
import {
  grantDefaults,
  grantFields,
  grantSchema,
  toGrantPayload,
  type GrantPrincipalType,
} from './access-forms';

/**
 * Grant a role on a resource (`POST /assignments`): to a user, a group or a token
 * (agent or API). Used for a project's members and access to a secret. The permission to grant is
 * that of the legacy, `/<type>/grant` on the resource — the same as revocation (`RevokeButton`).
 *
 * The principal lists come from the contract (`/users`, `/groups`, `/identities`,
 * `/applications`). A list that fails leaves its selector empty without blocking the others.
 */
export function GrantForm({
  tenantId,
  resource,
  defaultPrincipalType = 'user',
  initial,
  roleIds,
  roleHelp,
  permissionOn = resource,
  onDone,
  onCancel,
  testId = 'grant-form',
}: {
  tenantId: string;
  resource: { type: string; id: string };
  defaultPrincipalType?: GrantPrincipalType;
  /** Preselected principal (e.g. `{ principalClient: <id> }` from a token detail). */
  initial?: FormValues;
  /** Restricts the roles offered to those that make sense on this resource; all of them without it. */
  roleIds?: readonly string[];
  /** Replaces the help under the role, where "this resource only" would be wrong. */
  roleHelp?: string;
  /** Where the caller holds `/<type>/grant`, when the right comes from a parent of the resource. */
  permissionOn?: { type: string; id: string };
  onDone: () => void;
  onCancel?: () => void;
  testId?: string;
}) {
  const { t } = useTranslation();
  const queryClient = useQueryClient();
  const users = useQuery(membersQuery(tenantId));
  const groups = useQuery(groupsQuery(tenantId));
  const identities = useQuery(identitiesQuery(tenantId));
  const applications = useQuery(applicationsQuery(tenantId));
  const roles = useQuery(rolesQuery(tenantId));

  const option = (id: string | undefined, label: string | undefined): FieldOption[] =>
    id ? [{ value: id, label: label || id }] : [];
  const options = {
    users: (users.data ?? []).flatMap((user) =>
      option(
        user.id,
        [user.firstname, user.lastname].filter(Boolean).join(' ') || user.username || user.email,
      ),
    ),
    groups: (groups.data ?? []).flatMap((group) => option(group.id, group.name)),
    clients: [
      ...(identities.data ?? []).flatMap((identity) =>
        option(
          identity.id,
          t('access.grant.clientOption', {
            name: identity.name ?? identity.id ?? '',
            kind: t('access.tokens.kinds.agent'),
          }),
        ),
      ),
      ...(applications.data ?? []).flatMap((application) =>
        option(
          application.id,
          t('access.grant.clientOption', {
            name: application.name ?? application.id ?? '',
            kind: t('access.tokens.kinds.api'),
          }),
        ),
      ),
    ],
    roles: (roles.data ?? [])
      .filter((role) => !roleIds || roleIds.includes(role.id ?? ''))
      .flatMap((role) => option(role.id, role.name)),
  };

  const grant = useMutation({
    mutationFn: (payload: ReturnType<typeof toGrantPayload>) => createAssignment(payload),
    onSuccess: async () => {
      toast.success(t('access.grant.granted'));
      await queryClient.invalidateQueries({ queryKey: queryKeys.assignments(tenantId) });
      onDone();
    },
  });

  return (
    <ResourceForm
      mode="create"
      schema={grantSchema}
      fields={grantFields(t, options).map((field) =>
        roleHelp && field.name === 'roleId' ? { ...field, description: roleHelp } : field,
      )}
      initialValues={{ ...grantDefaults(defaultPrincipalType), ...initial }}
      toPayload={(values) => toGrantPayload(resource, values)}
      onCreate={(payload) => grant.mutateAsync(payload as ReturnType<typeof toGrantPayload>)}
      submitLabel={t('access.grant.submit')}
      {...(onCancel ? { onCancel } : {})}
      permission={{ permission: `/${resource.type}/grant`, resource: permissionOn }}
      testId={testId}
    />
  );
}
