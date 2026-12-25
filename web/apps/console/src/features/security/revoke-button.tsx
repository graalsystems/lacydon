// SPDX-License-Identifier: Apache-2.0
import { ShieldOffIcon } from 'lucide-react';
import { useState } from 'react';
import { useTranslation } from 'react-i18next';
import type { ContractAssignmentRow } from '@/api/contract';
import { Can } from '@/components/patterns';
import { Button } from '@/components/ui/button';
import { ConfirmDialog } from './confirm-dialog';
import { principalName } from './principals';
import { useRevokeAssignment } from './use-revoke';

/**
 * "Revoke" button of an assignment, guarded by `Can`. The permission to revoke is that of
 * **granting** on the resource of the assignment (`/project/grant`, `/tenant/grant`) — the
 * same chain as the legacy `app-grant-roles`. Not a permission on the assignment itself:
 * `assignment` is not a resource type of the RBAC model (`ResourceType` of the contract).
 */
export function RevokeButton({
  tenantId,
  row,
  testId,
  permissionOn,
}: {
  tenantId: string;
  row: ContractAssignmentRow;
  testId?: string;
  /** Where the caller holds `/<type>/grant`, when the right comes from a parent of the resource. */
  permissionOn?: { type: string; id: string };
}) {
  const { t } = useTranslation();
  const [open, setOpen] = useState(false);
  const revoke = useRevokeAssignment(tenantId);
  const resourceType = row.assignment?.resource_type ?? 'project';
  const resourceId = row.assignment?.resource_id ?? '';
  const role = row.role?.name ?? t('security.assignments.unknownRole');
  const principal = principalName(row, t('security.assignments.unknownPrincipal'));

  return (
    <>
      <Can
        permission={`/${resourceType}/grant`}
        resource={permissionOn ?? { type: resourceType, id: resourceId }}
        mode="disable"
      >
        <Button
          variant="ghost"
          size="xs"
          className="text-danger-text hover:text-danger-text"
          onClick={() => setOpen(true)}
          {...(testId ? { 'data-testid': testId } : {})}
        >
          <ShieldOffIcon />
          {t('security.assignments.revoke')}
        </Button>
      </Can>
      <ConfirmDialog
        open={open}
        onOpenChange={setOpen}
        title={t('security.assignments.revoke')}
        description={t('security.assignments.confirmRevoke', { role, principal })}
        confirmLabel={t('security.assignments.revoke')}
        pending={revoke.isPending}
        onConfirm={() => revoke.mutate(row, { onSettled: () => setOpen(false) })}
        testId="revoke-dialog"
      />
    </>
  );
}
