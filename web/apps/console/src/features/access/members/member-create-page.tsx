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
 * Nouvel utilisateur (porting README #3). `POST /users` crée l'utilisateur dans le realm Keycloak du
 * tenant ET son mot de passe (mesuré au chantier 11), puis la ligne locale. Le mot de passe initial
 * est saisi deux fois, masqué ; il n'est jamais relu.
 *
 * Revue TS-12 (déduit, non vérifié en base) : le backend conserverait aussi ce mot de passe EN CLAIR
 * dans `s_iam.user.password` (`R2DbcLocalUserRepositoryAdapterImpl`). Correctif côté backend (C2) ;
 * la console, elle, n'a pas d'autre moyen de créer un utilisateur au contrat.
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
