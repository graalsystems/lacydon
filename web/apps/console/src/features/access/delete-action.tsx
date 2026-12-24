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
 * Delete the resource of a detail screen: button guarded by `Can` (`disable` mode),
 * explicit confirmation, then invalidation of the lists and return to the list. A failure is STATED
 * (toast with the contract reason), like the act 7b revocation.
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
  /** Already translated labels: button, confirmation question, success toast. */
  label: string;
  confirm: string;
  deleted: string;
  /** Without a permission, the button is not guarded (API token: the backend judges the owner). */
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
      // Leave the screen BEFORE invalidating: the list key often covers that of the deleted
      // resource, still mounted; invalidated first, it fired a GET again and returned a 404 in the
      // console (dev, 2026-10-25: project, warehouse). Unmounted, it is inactive and is not refetched.
      await navigate({ to: backTo, replace: true });
      await Promise.all(invalidate.map((queryKey) => queryClient.invalidateQueries({ queryKey })));
    },
    // A permission refusal (401/403) is stated plainly and translated: the contract `message` is a technical
    // English text ("You need one of the following action: /user/delete on …").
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
