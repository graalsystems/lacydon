// SPDX-License-Identifier: Apache-2.0
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import { useNavigate } from '@tanstack/react-router';
import { useState } from 'react';
import { useTranslation } from 'react-i18next';
import { toast } from 'sonner';
import { z } from 'zod';
import { createRole, type ContractRole } from '@/api/contract';
import { permissionCatalogueQuery, queryKeys } from '@/api/queries';
import { PageHeader, ResourceForm, type FieldSpec, type FormValues } from '@/components/patterns';
import { PermissionPicker } from './permission-picker';

/**
 * Role — new: a name, a description and the permissions, chosen in the catalogue the server offers.
 * `POST /roles` needs `/tenant/admin`, and every permission given must be one the author holds.
 */
const schema = z.object({
  name: z.custom<string>((value) => typeof value === 'string' && value.trim().length >= 2, 'required'),
});

export function RoleForm({ tenantId }: { tenantId: string }) {
  const { t } = useTranslation();
  const navigate = useNavigate();
  const queryClient = useQueryClient();
  const catalogue = useQuery(permissionCatalogueQuery(tenantId));
  const [permissions, setPermissions] = useState<string[]>([]);

  const create = useMutation({
    mutationFn: (payload: unknown) => createRole(payload as Parameters<typeof createRole>[0]),
    onSuccess: async (role: ContractRole) => {
      toast.success(t('security.roles.created', { name: role.name ?? '' }));
      await queryClient.invalidateQueries({ queryKey: queryKeys.roles(tenantId) });
      await navigate({ to: role.id ? `/${tenantId}/roles/${role.id}` : `/${tenantId}/roles` });
    },
  });

  const fields: FieldSpec[] = [
    {
      name: 'name',
      kind: 'text',
      label: t('security.roles.fields.name'),
      description: t('security.roles.fields.nameHelp'),
      required: true,
      placeholder: 'Data steward',
    },
    { name: 'description', kind: 'textarea', label: t('security.roles.fields.description') },
  ];

  return (
    <div className="mx-auto max-w-3xl space-y-6 px-6 py-5">
      <PageHeader title={t('security.roles.newTitle')} description={t('security.roles.newSubtitle')} />
      <ResourceForm
        mode="create"
        schema={schema}
        fields={fields}
        initialValues={{ name: '', description: '' } satisfies FormValues}
        toPayload={(values) => {
          const description = typeof values['description'] === 'string' ? values['description'].trim() : '';
          return {
            name: String(values['name'] ?? '').trim(),
            type: 'custom',
            ...(description ? { description } : {}),
            ...(permissions.length ? { permissions } : {}),
          };
        }}
        onCreate={(payload) => create.mutateAsync(payload)}
        onCancel={() => void navigate({ to: `/${tenantId}/roles` })}
        permission={{ permission: '/tenant/admin', resource: { type: 'tenant', id: tenantId } }}
        mapServerError={(error) =>
          error.status === 403 ? { message: t('security.permissions.notHeld') } : {}
        }
        testId="role-form"
      >
        <section className="space-y-3">
          <h3 className="text-sm font-medium text-foreground">{t('security.roles.detail.permissions')}</h3>
          <PermissionPicker
            catalogue={catalogue.data ?? []}
            selected={permissions}
            onChange={setPermissions}
          />
        </section>
      </ResourceForm>
    </div>
  );
}
