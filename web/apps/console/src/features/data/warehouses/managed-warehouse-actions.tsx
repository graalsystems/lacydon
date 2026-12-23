// SPDX-License-Identifier: Apache-2.0
import { useMutation, useQueryClient } from '@tanstack/react-query';
import { useNavigate } from '@tanstack/react-router';
import { PlayIcon, SquareIcon, Trash2Icon } from 'lucide-react';
import { useId, useState } from 'react';
import { useTranslation } from 'react-i18next';
import { toast } from 'sonner';
import { Can, classifyError, problemDescription } from '@/components/patterns';
import { Button } from '@/components/ui/button';
import { Checkbox } from '@/components/ui/checkbox';
import {
  Dialog,
  DialogContent,
  DialogDescription,
  DialogFooter,
  DialogHeader,
  DialogTitle,
} from '@/components/ui/dialog';
import { Input } from '@/components/ui/input';
import { Label } from '@/components/ui/label';
import { Spinner } from '@/components/ui/spinner';
import { deleteFailureMessage } from '@/features/access/delete-messages';
import { canStart, canStop } from './managed-warehouse';
import {
  deleteDataWarehouse,
  startDataWarehouse,
  stopDataWarehouse,
  warehouseKeys,
  type ContractDataWarehouse,
} from './warehouse-api';

/**
 * Actions of a MANAGED database (ADR 0100) on the detail screen: start / stop (`POST …/start|stop`,
 * 202, permission `/datawarehouse/edit`) and delete (`DELETE …[?purge=true]`, permission `/datawarehouse/delete`).
 *
 * A 501 `feature_disabled` (installation without managed databases) is not an outage: neutral toast
 * "feature unavailable", never red (rule 2 of `apps/console/CLAUDE.md`).
 */
export function WarehousePowerActions({
  tenantId,
  warehouse,
}: {
  tenantId: string;
  warehouse: ContractDataWarehouse;
}) {
  const { t } = useTranslation();
  const queryClient = useQueryClient();
  const warehouseId = warehouse.id ?? '';
  const name = warehouse.name ?? warehouseId;
  const power = useMutation({
    mutationFn: (start: boolean) =>
      start ? startDataWarehouse(warehouseId) : stopDataWarehouse(warehouseId),
    onSuccess: async (_result, start) => {
      toast.success(
        t(start ? 'managedWarehouse.power.starting' : 'managedWarehouse.power.stopping', { name }),
      );
      await Promise.all([
        queryClient.invalidateQueries({ queryKey: warehouseKeys.warehouse(tenantId, warehouseId) }),
        queryClient.invalidateQueries({ queryKey: warehouseKeys.all(tenantId) }),
      ]);
    },
    onError: (error, start) => {
      const kind = classifyError(error);
      const title = t(start ? 'managedWarehouse.power.startFailed' : 'managedWarehouse.power.stopFailed');
      const description = problemDescription(t, kind, error);
      if (kind === 'unavailable') toast.info(title, { description });
      else toast.error(title, { description });
    },
  });
  const resource = { type: 'datawarehouse', id: warehouseId };
  const pending = power.isPending;
  return (
    <>
      <Can permission="/datawarehouse/edit" resource={resource} mode="disable">
        <Button
          variant="outline"
          disabled={pending || !canStart(warehouse.status)}
          onClick={() => power.mutate(true)}
          data-testid="warehouse-start"
        >
          {pending && power.variables === true ? <Spinner /> : <PlayIcon />}
          {t('managedWarehouse.power.start')}
        </Button>
      </Can>
      <Can permission="/datawarehouse/edit" resource={resource} mode="disable">
        <Button
          variant="outline"
          disabled={pending || !canStop(warehouse.status)}
          onClick={() => power.mutate(false)}
          data-testid="warehouse-stop"
        >
          {pending && power.variables === false ? <Spinner /> : <SquareIcon />}
          {t('managedWarehouse.power.stop')}
        </Button>
      </Can>
    </>
  );
}

/**
 * Delete a managed database. With the box unchecked, the volume is kept (`Retain`); checked, `purge=true`
 * erases the data for good: the confirmation then requires typing the warehouse's name.
 */
export function ManagedWarehouseDeleteAction({
  tenantId,
  warehouse,
}: {
  tenantId: string;
  warehouse: ContractDataWarehouse;
}) {
  const { t } = useTranslation();
  const navigate = useNavigate();
  const queryClient = useQueryClient();
  const purgeId = useId();
  const nameId = useId();
  const [open, setOpen] = useState(false);
  const [purge, setPurge] = useState(false);
  const [typed, setTyped] = useState('');
  const warehouseId = warehouse.id ?? '';
  const name = warehouse.name ?? warehouseId;

  const mutation = useMutation({
    mutationFn: (withVolume: boolean) => deleteDataWarehouse(warehouseId, { purge: withVolume }),
    onSuccess: async (_result, withVolume) => {
      toast.success(
        t(withVolume ? 'managedWarehouse.delete.purged' : 'managedWarehouse.delete.deleted', { name }),
      );
      // Leave the screen BEFORE invalidating (same reason as `DeleteAction`): otherwise the deleted
      // resource, still mounted, sends a GET again and yields a 404 in the console.
      await navigate({ to: `/${tenantId}/sql`, replace: true });
      await queryClient.invalidateQueries({ queryKey: warehouseKeys.all(tenantId) });
    },
    onError: (error) => toast.error(deleteFailureMessage(t, error)),
  });

  const confirmed = !purge || typed.trim() === name;
  const close = (next: boolean) => {
    setOpen(next);
    if (!next) {
      setPurge(false);
      setTyped('');
    }
  };

  return (
    <>
      <Can
        permission="/datawarehouse/delete"
        resource={{ type: 'datawarehouse', id: warehouseId }}
        mode="disable"
      >
        <Button
          variant="outline"
          className="text-danger-text"
          onClick={() => setOpen(true)}
          data-testid="warehouse-delete"
        >
          <Trash2Icon />
          {t('managedWarehouse.delete.action')}
        </Button>
      </Can>
      <Dialog open={open} onOpenChange={close}>
        <DialogContent data-testid="warehouse-delete-dialog">
          <DialogHeader>
            <DialogTitle>{t('managedWarehouse.delete.title', { name })}</DialogTitle>
            <DialogDescription>{t('managedWarehouse.delete.description')}</DialogDescription>
          </DialogHeader>
          <div className="space-y-3">
            <div className="flex items-start gap-2">
              <Checkbox
                id={purgeId}
                checked={purge}
                onCheckedChange={(checked) => {
                  setPurge(checked === true);
                  setTyped('');
                }}
                aria-describedby={`${purgeId}-help`}
                data-testid="warehouse-delete-purge"
                className="mt-0.5"
              />
              <div className="space-y-1">
                <Label htmlFor={purgeId} className="text-danger-text">
                  {t('managedWarehouse.delete.purge')}
                </Label>
                <p id={`${purgeId}-help`} className="text-2xs text-muted-foreground">
                  {t('managedWarehouse.delete.purgeHelp')}
                </p>
              </div>
            </div>
            {purge && (
              <div className="space-y-1.5">
                <Label htmlFor={nameId}>{t('managedWarehouse.delete.confirmName', { name })}</Label>
                <Input
                  id={nameId}
                  value={typed}
                  autoComplete="off"
                  spellCheck={false}
                  onChange={(event) => setTyped(event.target.value)}
                  data-testid="warehouse-delete-name"
                  className="font-mono"
                />
              </div>
            )}
          </div>
          <DialogFooter>
            <Button variant="outline" onClick={() => close(false)} disabled={mutation.isPending}>
              {t('common.cancel')}
            </Button>
            <Button
              variant="destructive"
              disabled={mutation.isPending || !confirmed}
              onClick={() => mutation.mutate(purge, { onSettled: () => close(false) })}
              data-testid="warehouse-delete-dialog-confirm"
            >
              {mutation.isPending && <Spinner />}
              {t(purge ? 'managedWarehouse.delete.confirmPurge' : 'managedWarehouse.delete.confirm')}
            </Button>
          </DialogFooter>
        </DialogContent>
      </Dialog>
    </>
  );
}
