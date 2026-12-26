// SPDX-License-Identifier: Apache-2.0
import { useMutation, useQueryClient } from '@tanstack/react-query';
import { useTranslation } from 'react-i18next';
import { toast } from 'sonner';
import { deleteAssignment, type ContractAssignmentRow } from '@/api/contract';
import { queryKeys } from '@/api/queries';
import { errorDetail, shareRefusal } from '@/components/patterns';
import { principalName } from './principals';

/**
 * THE revocation of act 7b: `DELETE /assignments/{id}`, then cache invalidation — the row
 * disappears without reload. A failure is **said** (red toast with the contract's reason):
 * the legacy kept it quiet (`e => { this.deleting = false; }`), and mid-demo nobody would have seen it.
 */
export function useRevokeAssignment(tenantId: string) {
  const { t } = useTranslation();
  const queryClient = useQueryClient();
  return useMutation({
    mutationFn: (row: ContractAssignmentRow) => deleteAssignment(row.assignment?.id ?? ''),
    onSuccess: async (_result, row) => {
      toast.success(
        t('security.assignments.revoked', {
          role: row.role?.name ?? t('security.assignments.unknownRole'),
          principal: principalName(row, t('security.assignments.unknownPrincipal')),
        }),
      );
      await queryClient.invalidateQueries({ queryKey: queryKeys.assignments(tenantId) });
    },
    onError: (error) =>
      toast.error(
        shareRefusal(t, error) ??
          t('security.assignments.revokeFailed', {
            detail: errorDetail(error) ?? t('security.common.unknownDetail'),
          }),
      ),
  });
}
