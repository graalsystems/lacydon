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
 * Accorder un rôle sur une ressource (`POST /assignments`) : à un utilisateur, un groupe ou un jeton
 * (agent ou API). Sert aux membres d'un projet et à l'accès d'un secret. Le droit d'accorder est
 * celui du legacy, `/<type>/grant` sur la ressource — le même que la révocation (`RevokeButton`).
 *
 * Les listes de principaux viennent du contrat (`/users`, `/groups`, `/identities`,
 * `/applications`). Une liste qui échoue laisse son sélecteur vide sans bloquer les autres.
 */
export function GrantForm({
  tenantId,
  resource,
  defaultPrincipalType = 'user',
  initial,
  onDone,
  onCancel,
  testId = 'grant-form',
}: {
  tenantId: string;
  resource: { type: string; id: string };
  defaultPrincipalType?: GrantPrincipalType;
  /** Principal présélectionné (ex. `{ principalClient: <id> }` depuis le détail d'un jeton). */
  initial?: FormValues;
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
    roles: (roles.data ?? []).flatMap((role) => option(role.id, role.name)),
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
      fields={grantFields(t, options)}
      initialValues={{ ...grantDefaults(defaultPrincipalType), ...initial }}
      toPayload={(values) => toGrantPayload(resource, values)}
      onCreate={(payload) => grant.mutateAsync(payload as ReturnType<typeof toGrantPayload>)}
      submitLabel={t('access.grant.submit')}
      {...(onCancel ? { onCancel } : {})}
      permission={{ permission: `/${resource.type}/grant`, resource }}
      testId={testId}
    />
  );
}
