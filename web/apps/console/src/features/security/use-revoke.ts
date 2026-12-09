// SPDX-License-Identifier: Apache-2.0
import { useMutation, useQueryClient } from '@tanstack/react-query';
import { useTranslation } from 'react-i18next';
import { toast } from 'sonner';
import { deleteAssignment, type ContractAssignmentRow } from '@/api/contract';
import { queryKeys } from '@/api/queries';
import { errorDetail } from '@/components/patterns';
import { principalName } from './principals';

/**
 * LA révocation de l'acte 7b : `DELETE /assignments/{id}`, puis invalidation du cache — la ligne
 * disparaît sans rechargement. Un échec est **dit** (toast rouge avec la raison du contrat) :
 * le legacy le taisait (`e => { this.deleting = false; }`), et en pleine démo personne ne l'aurait vu.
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
        t('security.assignments.revokeFailed', {
          detail: errorDetail(error) ?? t('security.common.unknownDetail'),
        }),
      ),
  });
}
