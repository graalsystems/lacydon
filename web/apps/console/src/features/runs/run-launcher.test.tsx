// SPDX-License-Identifier: Apache-2.0
import { fireEvent, screen, waitFor } from '@testing-library/react';
import { toast } from 'sonner';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { createRun, type ContractRun } from '@/api/contract';
import { renderWithProviders, stubFetch } from '@/test/render';
import { useRunLauncher } from './run-launcher';

function Launcher({
  onLaunched,
  askInstanceType = false,
}: {
  onLaunched: (run: ContractRun) => void;
  askInstanceType?: boolean;
}) {
  const launcher = useRunLauncher<ContractRun>({
    tenantId: 'energie-demo',
    onLaunched,
    failureMessage: 'échec',
  });
  return (
    <>
      <button
        type="button"
        onClick={() =>
          void launcher.start(
            (infrastructureId, instanceType) =>
              createRun('job_1', {
                infrastructure_id: infrastructureId,
                ...(instanceType ? { instance_type: instanceType } : {}),
              }),
            undefined,
            { askInstanceType },
          )
        }
      >
        go
      </button>
      {launcher.dialog}
    </>
  );
}

const RUN = { id: 'run_1', job_id: 'job_1', name: '#1', status: 'queued' };

/** Corps JSON des `POST …/runs` envoyés par la console. */
function postedRuns(): unknown[] {
  const calls = (fetch as unknown as { mock: { calls: [RequestInfo | URL, RequestInit | undefined][] } }).mock
    .calls;
  return calls
    .filter(([url, init]) => String(url).includes('/jobs/job_1/runs') && init?.method === 'POST')
    .map(([, init]) => JSON.parse(String(init?.body)) as unknown);
}

describe('useRunLauncher — le bouton « Exécuter » envoie une infrastructure', () => {
  afterEach(() => vi.unstubAllGlobals());

  it('une seule infrastructure : le run part aussitôt, avec son id (plus jamais `{}`)', async () => {
    stubFetch([
      { match: /\/infrastructures$/u, body: [{ id: 'inf_graal_run', name: 'graal-run' }] },
      { match: /\/jobs\/job_1\/runs$/u, status: 201, body: RUN },
    ]);
    const onLaunched = vi.fn();
    renderWithProviders(<Launcher onLaunched={onLaunched} />);
    fireEvent.click(screen.getByText('go'));
    await waitFor(() => expect(onLaunched).toHaveBeenCalledWith(RUN));
    expect(postedRuns()).toEqual([{ infrastructure_id: 'inf_graal_run' }]);
    expect(screen.queryByTestId('run-launch-dialog')).toBeNull();
  });

  it.each(['NO_VALID_PAYMENT_METHOD', 'PAYMENT_VALID_METHOD_NOT_FOUND'])(
    'sans moyen de paiement valide (400 %s) : le toast le dit, pas « échec »',
    async (code) => {
      stubFetch([
        { match: /\/infrastructures$/u, body: [{ id: 'inf_graal_run', name: 'graal-run' }] },
        {
          match: /\/jobs\/job_1\/runs$/u,
          status: 400,
          body: { code, message: 'No valid payment method found' },
        },
      ]);
      const error = vi.spyOn(toast, 'error');
      const onLaunched = vi.fn();
      renderWithProviders(<Launcher onLaunched={onLaunched} />);
      fireEvent.click(screen.getByText('go'));
      await waitFor(() =>
        expect(error).toHaveBeenCalledWith('No valid payment method', expect.objectContaining({})),
      );
      expect(onLaunched).not.toHaveBeenCalled();
    },
  );

  it('plusieurs infrastructures : un dialogue demande laquelle, puis le run part avec elle', async () => {
    stubFetch([
      {
        match: /\/infrastructures$/u,
        body: [
          { id: 'inf_graal_run', name: 'graal-run' },
          { id: 'inf_gpu', name: 'graal-run-gpu' },
        ],
      },
      { match: /\/jobs\/job_1\/runs$/u, status: 201, body: RUN },
    ]);
    const onLaunched = vi.fn();
    renderWithProviders(<Launcher onLaunched={onLaunched} />);
    fireEvent.click(screen.getByText('go'));
    await screen.findByTestId('run-launch-dialog');
    expect(postedRuns()).toEqual([]);
    fireEvent.click(screen.getByTestId('run-launch-form-submit'));
    await waitFor(() => expect(onLaunched).toHaveBeenCalledWith(RUN));
    expect(postedRuns()).toEqual([{ infrastructure_id: 'inf_graal_run' }]);
  });

  it('F4.2 : « Exécuter sur… » ouvre toujours le dialogue (type d’instance) ; laissé au job, rien n’est envoyé de plus', async () => {
    stubFetch([
      { match: /\/infrastructures$/u, body: [{ id: 'inf_graal_run', name: 'graal-run' }] },
      { match: /\/instance-types$/u, body: [{ id: 'Standard_General_G0_v1', cpus: 1 }] },
      { match: /\/jobs\/job_1\/runs$/u, status: 201, body: RUN },
    ]);
    const onLaunched = vi.fn();
    renderWithProviders(<Launcher onLaunched={onLaunched} askInstanceType />);
    fireEvent.click(screen.getByText('go'));
    await screen.findByTestId('run-launch-dialog');
    expect(postedRuns()).toEqual([]);
    fireEvent.click(screen.getByTestId('run-launch-form-submit'));
    await waitFor(() => expect(onLaunched).toHaveBeenCalledWith(RUN));
    expect(postedRuns()).toEqual([{ infrastructure_id: 'inf_graal_run' }]);
  });

  it('aucune infrastructure : aucune requête de création n’est envoyée', async () => {
    stubFetch([{ match: /\/infrastructures$/u, body: [] }]);
    const onLaunched = vi.fn();
    renderWithProviders(<Launcher onLaunched={onLaunched} />);
    fireEvent.click(screen.getByText('go'));
    await waitFor(() =>
      expect((fetch as unknown as { mock: { calls: unknown[] } }).mock.calls.length).toBe(1),
    );
    expect(postedRuns()).toEqual([]);
    expect(onLaunched).not.toHaveBeenCalled();
  });
});
