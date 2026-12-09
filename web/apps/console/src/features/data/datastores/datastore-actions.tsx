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
import {
  datastoreKeys,
  deleteDataStore,
  startDataStore,
  stopDataStore,
  type ContractDataStore,
} from './datastore-api';
import { canStart, canStop } from './datastore-model';

/**
 * Gestes d'un magasin géré sur son détail (ADR 0120) : démarrer / arrêter (`POST …/start|stop`, 202, droit
 * `/datastore/edit` ; arrêté, il sort de la somme des quotas) et supprimer (`DELETE …[?purge=true]`, droit
 * `/datastore/delete`). Un 501 `feature_disabled` est « fonction indisponible » en toast neutre, jamais rouge.
 */
export function DataStorePowerActions({ tenantId, store }: { tenantId: string; store: ContractDataStore }) {
  const { t } = useTranslation();
  const queryClient = useQueryClient();
  const datastoreId = store.id ?? '';
  const name = store.name ?? datastoreId;
  const power = useMutation({
    mutationFn: (start: boolean) => (start ? startDataStore(datastoreId) : stopDataStore(datastoreId)),
    onSuccess: async (_result, start) => {
      toast.success(t(start ? 'datastores.power.starting' : 'datastores.power.stopping', { name }));
      await Promise.all([
        queryClient.invalidateQueries({ queryKey: datastoreKeys.datastore(tenantId, datastoreId) }),
        queryClient.invalidateQueries({ queryKey: datastoreKeys.all(tenantId) }),
      ]);
    },
    onError: (error, start) => {
      const kind = classifyError(error);
      const title = t(start ? 'datastores.power.startFailed' : 'datastores.power.stopFailed');
      const description = problemDescription(t, kind, error);
      if (kind === 'unavailable') toast.info(title, { description });
      else toast.error(title, { description });
    },
  });
  const resource = { type: 'datastore', id: datastoreId };
  const pending = power.isPending;
  return (
    <>
      <Can permission="/datastore/edit" resource={resource} mode="disable">
        <Button
          variant="outline"
          disabled={pending || !canStart(store.status)}
          onClick={() => power.mutate(true)}
          data-testid="datastore-start"
        >
          {pending && power.variables === true ? <Spinner /> : <PlayIcon />}
          {t('datastores.power.start')}
        </Button>
      </Can>
      <Can permission="/datastore/edit" resource={resource} mode="disable">
        <Button
          variant="outline"
          disabled={pending || !canStop(store.status)}
          onClick={() => power.mutate(false)}
          data-testid="datastore-stop"
        >
          {pending && power.variables === false ? <Spinner /> : <SquareIcon />}
          {t('datastores.power.stop')}
        </Button>
      </Can>
    </>
  );
}

/**
 * Supprimer un magasin. Sans case cochée, ses volumes sont conservés ; cochée, `purge=true` les efface sans
 * retour : la confirmation exige alors de saisir le nom du magasin.
 */
export function DataStoreDeleteAction({ tenantId, store }: { tenantId: string; store: ContractDataStore }) {
  const { t } = useTranslation();
  const navigate = useNavigate();
  const queryClient = useQueryClient();
  const purgeId = useId();
  const nameId = useId();
  const [open, setOpen] = useState(false);
  const [purge, setPurge] = useState(false);
  const [typed, setTyped] = useState('');
  const datastoreId = store.id ?? '';
  const name = store.name ?? datastoreId;

  const mutation = useMutation({
    mutationFn: (withVolumes: boolean) => deleteDataStore(datastoreId, { purge: withVolumes }),
    onSuccess: async (_result, withVolumes) => {
      toast.success(t(withVolumes ? 'datastores.delete.purged' : 'datastores.delete.deleted', { name }));
      // Quitter l'écran AVANT d'invalider : sinon le magasin supprimé, encore monté, repart en GET (404).
      await navigate({ to: `/${tenantId}/datastores`, replace: true });
      await queryClient.invalidateQueries({ queryKey: datastoreKeys.all(tenantId) });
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
      <Can permission="/datastore/delete" resource={{ type: 'datastore', id: datastoreId }} mode="disable">
        <Button
          variant="outline"
          className="text-danger-text"
          onClick={() => setOpen(true)}
          data-testid="datastore-delete"
        >
          <Trash2Icon />
          {t('datastores.delete.action')}
        </Button>
      </Can>
      <Dialog open={open} onOpenChange={close}>
        <DialogContent data-testid="datastore-delete-dialog">
          <DialogHeader>
            <DialogTitle>{t('datastores.delete.title', { name })}</DialogTitle>
            <DialogDescription>{t('datastores.delete.description')}</DialogDescription>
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
                data-testid="datastore-delete-purge"
                className="mt-0.5"
              />
              <div className="space-y-1">
                <Label htmlFor={purgeId} className="text-danger-text">
                  {t('datastores.delete.purge')}
                </Label>
                <p id={`${purgeId}-help`} className="text-2xs text-muted-foreground">
                  {t('datastores.delete.purgeHelp')}
                </p>
              </div>
            </div>
            {purge && (
              <div className="space-y-1.5">
                <Label htmlFor={nameId}>{t('datastores.delete.confirmName', { name })}</Label>
                <Input
                  id={nameId}
                  value={typed}
                  autoComplete="off"
                  spellCheck={false}
                  onChange={(event) => setTyped(event.target.value)}
                  data-testid="datastore-delete-name"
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
              data-testid="datastore-delete-dialog-confirm"
            >
              {mutation.isPending && <Spinner />}
              {t(purge ? 'datastores.delete.confirmPurge' : 'datastores.delete.confirm')}
            </Button>
          </DialogFooter>
        </DialogContent>
      </Dialog>
    </>
  );
}
