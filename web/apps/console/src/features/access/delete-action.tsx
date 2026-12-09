// SPDX-License-Identifier: Apache-2.0
import { useMutation, useQueryClient, type QueryKey } from '@tanstack/react-query';
import { useNavigate } from '@tanstack/react-router';
import { Trash2Icon } from 'lucide-react';
import { useState } from 'react';
import { useTranslation } from 'react-i18next';
import { toast } from 'sonner';
import { Can, type ResourceRef } from '@/components/patterns';
import { Button } from '@/components/ui/button';
import { ConfirmDialog } from '@/features/security/confirm-dialog';
import { deleteFailureMessage } from './delete-messages';

/**
 * Supprimer la ressource d'un écran de détail : bouton gardé par `Can` (mode `disable`),
 * confirmation explicite, puis invalidation des listes et retour à la liste. Un échec est DIT
 * (toast avec la raison du contrat), comme la révocation de l'acte 7b.
 */
export function DeleteAction({
  label,
  confirm,
  deleted,
  permission,
  resource,
  remove,
  invalidate,
  backTo,
  testId,
}: {
  /** Libellés déjà traduits : bouton, question de confirmation, toast de succès. */
  label: string;
  confirm: string;
  deleted: string;
  /** Sans permission, le bouton n'est pas gardé (jeton API : le backend juge le propriétaire). */
  permission?: string;
  resource?: ResourceRef;
  remove: () => Promise<unknown>;
  invalidate: QueryKey[];
  backTo: string;
  testId: string;
}) {
  const { t } = useTranslation();
  const navigate = useNavigate();
  const queryClient = useQueryClient();
  const [open, setOpen] = useState(false);

  const mutation = useMutation({
    mutationFn: remove,
    onSuccess: async () => {
      toast.success(deleted);
      // Quitter l'écran AVANT d'invalider : la clé de la liste couvre souvent celle de la ressource
      // supprimée, encore montée ; invalidée d'abord, elle repartait en GET et rendait un 404 en
      // console (dev, 2026-10-25 : projet, entrepôt). Démontée, elle est inactive et n'est pas relancée.
      await navigate({ to: backTo, replace: true });
      await Promise.all(invalidate.map((queryKey) => queryClient.invalidateQueries({ queryKey })));
    },
    // Un refus de droit (401/403) est dit en clair et traduit : le `message` du contrat est un texte
    // anglais technique (« You need one of the following action: /user/delete on … »).
    onError: (error) => toast.error(deleteFailureMessage(t, error)),
  });

  const button = (
    <Button variant="outline" className="text-danger-text" onClick={() => setOpen(true)} data-testid={testId}>
      <Trash2Icon />
      {label}
    </Button>
  );

  return (
    <>
      {permission && resource ? (
        <Can permission={permission} resource={resource} mode="disable">
          {button}
        </Can>
      ) : (
        button
      )}
      <ConfirmDialog
        open={open}
        onOpenChange={setOpen}
        title={label}
        description={confirm}
        confirmLabel={label}
        pending={mutation.isPending}
        onConfirm={() => mutation.mutate(undefined, { onSettled: () => setOpen(false) })}
        testId={`${testId}-dialog`}
      />
    </>
  );
}
