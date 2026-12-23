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
    failureMessage: 'failure',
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

/** JSON bodies of the `POST …/runs` sent by the console. */
function postedRuns(): unknown[] {
  const calls = (fetch as unknown as { mock: { calls: [RequestInfo | URL, RequestInit | undefined][] } }).mock
    .calls;
  return calls
    .filter(([url, init]) => String(url).includes('/jobs/job_1/runs') && init?.method === 'POST')
    .map(([, init]) => JSON.parse(String(init?.body)) as unknown);
}

describe('useRunLauncher — the “Exécuter” button sends an infrastructure', () => {
  afterEach(() => vi.unstubAllGlobals());

  it('a single infrastructure: the run starts at once, with its id (never `{}` anymore)', async () => {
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
    'without a valid payment method (400 %s): the toast says so, not “failure”',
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

  it('several infrastructures: a dialog asks which one, then the run starts with it', async () => {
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

  it('F4.2: “Run on…” always opens the dialog (instance type); left to the job, nothing more is sent', async () => {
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

  it('no infrastructure: no creation request is sent', async () => {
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
