// SPDX-License-Identifier: Apache-2.0
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import { useState } from 'react';
import { useTranslation } from 'react-i18next';
import { toast } from 'sonner';
import { replaceRolePermissions } from '@/api/contract';
import { permissionCatalogueQuery, queryKeys, rolePermissionsQuery } from '@/api/queries';
import { classifyError, problemDescription, ResourceState, usePermission } from '@/components/patterns';
import { Button } from '@/components/ui/button';
import { Spinner } from '@/components/ui/spinner';
import { actionLabel, groupPermissions, resourceLabel } from './permission-labels';
import { PermissionPicker } from './permission-picker';

/**
 * The permissions of a role. A custom role is edited here by whoever administers the organisation; a
 * built-in one, or any other reader, sees the list.
 */
export function RolePermissions({
  tenantId,
  roleId,
  editable,
}: {
  tenantId: string;
  roleId: string;
  editable: boolean;
}) {
  const { t } = useTranslation();
  const admin = usePermission('/tenant/admin', { type: 'tenant', id: tenantId });
  const permissions = useQuery(rolePermissionsQuery(tenantId, roleId));
  const canEdit = editable && admin.allowed;

  return (
    <section className="space-y-3" data-testid="role-permissions">
      <div>
        <h3 className="text-sm font-medium text-foreground">{t('security.roles.detail.permissions')}</h3>
        <p className="text-2xs text-muted-foreground">
          {t(editable ? 'security.roles.detail.editHint' : 'security.roles.detail.permissionsHint')}
        </p>
      </div>
      {permissions.isPending ? (
        <ResourceState kind="loading" rows={2} />
      ) : permissions.error ? (
        <ResourceState kind={classifyError(permissions.error)} />
      ) : canEdit ? (
        <Editor tenantId={tenantId} roleId={roleId} saved={permissions.data ?? []} />
      ) : (permissions.data ?? []).length === 0 ? (
        <ResourceState kind="empty" description={t('security.roles.detail.noPermissions')} />
      ) : (
        <PermissionList permissions={permissions.data ?? []} />
      )}
    </section>
  );
}

function PermissionList({ permissions }: { permissions: readonly string[] }) {
  const { t } = useTranslation();
  return (
    <dl className="space-y-1.5 text-control">
      {groupPermissions(permissions).map((group) => (
        <div key={group.resource} className="flex flex-wrap items-baseline gap-2">
          <dt className="w-44 shrink-0 text-muted-foreground">{resourceLabel(t, group.resource)}</dt>
          <dd className="flex flex-wrap gap-1.5">
            {group.permissions.map(({ permission, action }) => (
              <span
                key={permission}
                className="rounded-md bg-surface-2 px-2 py-0.5 text-xs text-foreground"
                data-permission={permission}
                title={permission}
              >
                {actionLabel(t, action)}
              </span>
            ))}
          </dd>
        </div>
      ))}
    </dl>
  );
}

function Editor({ tenantId, roleId, saved }: { tenantId: string; roleId: string; saved: readonly string[] }) {
  const { t } = useTranslation();
  const queryClient = useQueryClient();
  const catalogue = useQuery(permissionCatalogueQuery(tenantId));
  // `null` = untouched: the boxes then follow what the server holds.
  const [draft, setDraft] = useState<string[] | null>(null);
  const selected = draft ?? [...saved];
  const changed = draft !== null && [...draft].sort().join() !== [...saved].sort().join();

  const save = useMutation({
    mutationFn: (permissions: string[]) => replaceRolePermissions(roleId, permissions),
    onSuccess: async (stored) => {
      queryClient.setQueryData(queryKeys.rolePermissions(tenantId, roleId), stored);
      setDraft(null);
      toast.success(t('security.roles.detail.saved'));
      // The caller may hold this role: what they may do has to be asked again.
      await queryClient.invalidateQueries({ queryKey: [tenantId, 'permissions'] });
    },
    onError: (error) => {
      const kind = classifyError(error);
      toast.error(
        t('security.roles.detail.saveFailed', {
          detail:
            kind === 'forbidden' ? t('security.permissions.notHeld') : problemDescription(t, kind, error),
        }),
      );
    },
  });

  if (catalogue.isPending) return <ResourceState kind="loading" rows={4} />;
  if (catalogue.error) return <ResourceState kind={classifyError(catalogue.error)} />;

  return (
    <div className="space-y-4">
      <PermissionPicker
        // What the role holds and the catalogue no longer offers gets a box too: the server refuses it,
        // so it has to be possible to untick.
        catalogue={[...new Set([...catalogue.data, ...saved])]}
        selected={selected}
        onChange={setDraft}
        disabled={save.isPending}
      />
      <div className="flex items-center gap-2 border-t pt-4">
        <Button
          disabled={!changed || save.isPending}
          onClick={() => save.mutate(selected)}
          data-testid="role-permissions-save"
        >
          {save.isPending && <Spinner />}
          {t('patterns.form.save')}
        </Button>
        {changed && (
          <Button variant="ghost" onClick={() => setDraft(null)} disabled={save.isPending}>
            {t('patterns.form.cancel')}
          </Button>
        )}
      </div>
    </div>
  );
}
