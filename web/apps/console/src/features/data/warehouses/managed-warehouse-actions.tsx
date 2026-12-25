// SPDX-License-Identifier: Apache-2.0
import { ApiError } from '@graal/api';
import { useMutation, useQueryClient } from '@tanstack/react-query';
import { useNavigate } from '@tanstack/react-router';
import { PlayIcon, RotateCwIcon, SquareIcon, Trash2Icon } from 'lucide-react';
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
import { canStart, canStop, isDedicatedSqlEngine, isDedicatedTrino } from './managed-warehouse';
import {
  deleteDataWarehouse,
  restartDataWarehouse,
  startDataWarehouse,
  stopDataWarehouse,
  warehouseKeys,
  type ContractDataWarehouse,
} from './warehouse-api';

/**
 * Actions of a warehouse graal deploys, on the detail screen: start / stop for a managed database or a
 * dedicated engine (`POST …/start|stop`), restart for a dedicated Trino (`POST …/rotate`). All 202, all
 * under `/datawarehouse/edit`.
 *
 * A 501 `feature_disabled` (installation without the feature) is not an outage: neutral toast
 * "feature unavailable", never red (rule 2 of `apps/console/CLAUDE.md`).
 */
export function WarehousePowerActions({
  tenantId,
  warehouse,
  onRestartRequested,
}: {
  tenantId: string;
  warehouse: ContractDataWarehouse;
  onRestartRequested: () => void;
}) {
  const { t } = useTranslation();
  const queryClient = useQueryClient();
  const [confirming, setConfirming] = useState(false);
  const warehouseId = warehouse.id ?? '';
  const name = warehouse.name ?? warehouseId;
  const engine = isDedicatedSqlEngine(warehouse);
  const refresh = () =>
    Promise.all([
      queryClient.invalidateQueries({ queryKey: warehouseKeys.warehouse(tenantId, warehouseId) }),
      queryClient.invalidateQueries({ queryKey: warehouseKeys.all(tenantId) }),
    ]);
  const report = (title: string, error: unknown) => {
    const kind = classifyError(error);
    const description = problemDescription(t, kind, error);
    if (kind === 'unavailable') toast.info(title, { description });
    else toast.error(title, { description });
  };

  const power = useMutation({
    mutationFn: (start: boolean) =>
      start ? startDataWarehouse(warehouseId) : stopDataWarehouse(warehouseId),
    onSuccess: async (_result, start) => {
      // An engine has no volume: its stop has nothing to say about one.
      const stopped = engine ? 'managedWarehouse.power.engineStopping' : 'managedWarehouse.power.stopping';
      toast.success(t(start ? 'managedWarehouse.power.starting' : stopped, { name }));
      await refresh();
    },
    onError: (error, start) => {
      const failed = engine
        ? start
          ? 'managedWarehouse.power.engineStartFailed'
          : 'managedWarehouse.power.engineStopFailed'
        : start
          ? 'managedWarehouse.power.startFailed'
          : 'managedWarehouse.power.stopFailed';
      report(t(failed), error);
    },
  });

  const restart = useMutation({
    mutationFn: () => restartDataWarehouse(warehouseId),
    onSuccess: async () => {
      toast.success(t('managedWarehouse.restart.requested', { name }));
      onRestartRequested();
      await refresh();
    },
    onError: async (error) => {
      // The server's text is technical: each refusal it documents has its own sentence.
      const status = error instanceof ApiError ? error.status : undefined;
      if (status === 409) toast.info(t('managedWarehouse.restart.inProgress'));
      else if (status === 501) toast.info(t('managedWarehouse.restart.unavailable'));
      else if (status === 400) toast.error(t('managedWarehouse.restart.notRunning'));
      else report(t('managedWarehouse.restart.failed'), error);
      // The refusal says the state on screen is out of date.
      await refresh();
    },
  });

  const resource = { type: 'datawarehouse', id: warehouseId };
  const pending = power.isPending || restart.isPending;
  return (
    <>
      <Can permission="/datawarehouse/edit" resource={resource} mode="disable">
        <Button
          variant="outline"
          disabled={pending || !canStart(warehouse.status)}
          onClick={() => power.mutate(true)}
          data-testid="warehouse-start"
        >
          {power.isPending && power.variables === true ? <Spinner /> : <PlayIcon />}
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
          {power.isPending && power.variables === false ? <Spinner /> : <SquareIcon />}
          {t('managedWarehouse.power.stop')}
        </Button>
      </Can>
      {isDedicatedTrino(warehouse) && (
        <>
          <Can permission="/datawarehouse/edit" resource={resource} mode="disable">
            <Button
              variant="outline"
              disabled={pending || warehouse.status !== 'running'}
              onClick={() => setConfirming(true)}
              data-testid="warehouse-restart"
            >
              {restart.isPending ? <Spinner /> : <RotateCwIcon />}
              {t('managedWarehouse.restart.action')}
            </Button>
          </Can>
          <Dialog open={confirming} onOpenChange={setConfirming}>
            <DialogContent data-testid="warehouse-restart-dialog">
              <DialogHeader>
                <DialogTitle>{t('managedWarehouse.restart.title', { name })}</DialogTitle>
                <DialogDescription>{t('managedWarehouse.restart.description')}</DialogDescription>
              </DialogHeader>
              <DialogFooter>
                <Button variant="outline" onClick={() => setConfirming(false)}>
                  {t('common.cancel')}
                </Button>
                <Button
                  onClick={() => {
                    setConfirming(false);
                    restart.mutate();
                  }}
                  data-testid="warehouse-restart-dialog-confirm"
                >
                  {t('managedWarehouse.restart.confirm')}
                </Button>
              </DialogFooter>
            </DialogContent>
          </Dialog>
        </>
      )}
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
