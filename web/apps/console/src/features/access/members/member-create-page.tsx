// SPDX-License-Identifier: Apache-2.0
import { useMutation, useQueryClient } from '@tanstack/react-query';
import { useNavigate } from '@tanstack/react-router';
import { useTranslation } from 'react-i18next';
import { toast } from 'sonner';
import { PageHeader, ResourceForm } from '@/components/patterns';
import { accessHref, accessKeys, createMember } from '../access-api';
import { memberCreateSchema, memberFields, toMemberCreatePayload } from '../access-forms';
import { EphemeralMutations } from '../ephemeral-mutations';

/**
 * New user (porting README #3). `POST /users` creates the user in the tenant's Keycloak realm
 * AND their password (measured in workstream 11), then the local row. The initial password
 * is typed twice, masked; it is never read back.
 *
 * TS-12 review (deduced, not verified in the database): the backend would also keep this password IN CLEAR
 * TEXT in `s_iam.user.password` (`R2DbcLocalUserRepositoryAdapterImpl`). Fix on the backend side (C2);
 * the console has no other way to create a user through the contract.
 */
export function MemberCreatePage({ tenantId }: { tenantId: string }) {
  const { t } = useTranslation();
  const navigate = useNavigate();
  const queryClient = useQueryClient();
  const create = useMutation({
    mutationFn: (payload: ReturnType<typeof toMemberCreatePayload>) => createMember(payload),
    gcTime: 0,
    onSuccess: async (member) => {
      toast.success(t('access.members.created', { name: member.username ?? '' }));
      await queryClient.invalidateQueries({ queryKey: accessKeys.members(tenantId) });
      await navigate({
        to: member.id ? accessHref.member(tenantId, member.id) : accessHref.members(tenantId),
      });
    },
  });

  return (
    <div className="mx-auto max-w-3xl space-y-6 px-6 py-5">
      <PageHeader title={t('access.members.newTitle')} description={t('access.members.newSubtitle')} />
      <EphemeralMutations>
        <ResourceForm
          mode="create"
          schema={memberCreateSchema(t)}
          fields={memberFields(t, 'create')}
          initialValues={{
            username: '',
            firstname: '',
            lastname: '',
            email: '',
            description: '',
            password: '',
            confirm: '',
          }}
          toPayload={toMemberCreatePayload}
          onCreate={(payload) => create.mutateAsync(payload as ReturnType<typeof toMemberCreatePayload>)}
          onCancel={() => void navigate({ to: accessHref.members(tenantId) })}
          permission={{ permission: '/user/create', resource: { type: 'tenant', id: tenantId } }}
          testId="member-form"
        />
      </EphemeralMutations>
    </div>
  );
}
