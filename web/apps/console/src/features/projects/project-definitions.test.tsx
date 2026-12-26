// SPDX-License-Identifier: Apache-2.0
import { fireEvent, screen, waitFor } from '@testing-library/react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { PermissionsProvider } from '@/components/patterns';
import { createTestQueryClient, renderWithProviders, seedPermissions, stubFetch } from '@/test/render';
import { ProjectDefinitionsSection } from './project-definitions';

const TENANT = 'energie-demo';

const render = (granted = ['/project/edit'], name = 'conso energie') =>
  renderWithProviders(
    <PermissionsProvider tenantId={TENANT}>
      <ProjectDefinitionsSection tenantId={TENANT} projectId="prj_conso" name={name} />
    </PermissionsProvider>,
    {
      client: seedPermissions(createTestQueryClient(), {
        tenantId: TENANT,
        resource: { type: 'project', id: 'prj_conso' },
        granted,
      }),
    },
  );

const calls = () =>
  (fetch as unknown as { mock: { calls: [RequestInfo, RequestInit][] } }).mock.calls
    .map(([url, init]) => ({ url: String(url), init }))
    .filter(({ url }) => url.includes('/imports/project'));

const chooseFile = () =>
  fireEvent.change(screen.getByTestId('project-import-file'), {
    target: { files: [new File(['zip'], 'definitions.zip', { type: 'application/zip' })] },
  });

const PLAN = {
  digest: 'abc123',
  applicable: true,
  changes: [
    { kind: 'job', name: 'load', action: 'create', schedule_held_back: true },
    { kind: 'workflow', name: 'daily', action: 'update', fields: [{ path: '/tasks' }] },
    { kind: 'connection', name: 'lake', action: 'unchanged' },
  ],
};

describe('project definitions', () => {
  afterEach(() => {
    vi.unstubAllGlobals();
  });

  it('says what the export leaves out and warns before offering the download', async () => {
    stubFetch([
      {
        match: /\/projects\/prj_conso\/export\?summary=true$/u,
        body: { counts: { job: 2 }, left_out: { run: 14 }, requires: ['@{bucket:raw}'] },
      },
    ]);
    render([]);
    expect(screen.queryByTestId('project-export-download')).toBeNull();
    fireEvent.click(screen.getByTestId('project-export-open'));
    const summary = await screen.findByTestId('project-export-summary');
    expect(summary.textContent).toContain('Job runs: 14');
    expect(summary.textContent).toContain('Bucket: raw');
    expect(summary.textContent).not.toContain('@{');
    expect(screen.getByTestId('project-export-warning')).toBeTruthy();
    expect(screen.getByTestId('project-export-download')).toBeTruthy();
    // Without the right to edit the project, there is no import.
    expect(screen.queryByTestId('project-import')).toBeNull();
  });

  it('reads the plan as a dry run, then writes exactly that plan', async () => {
    stubFetch([
      { match: /dry_run=true/u, body: PLAN },
      {
        match: /dry_run=false/u,
        body: { complete: true, items: [{ kind: 'job', name: 'load', outcome: 'created' }] },
      },
    ]);
    render();
    expect(screen.queryByTestId('project-import-apply')).toBeNull();
    chooseFile();
    fireEvent.click(screen.getByTestId('project-import-plan'));
    const report = await screen.findByTestId('project-import-report');
    expect(report.textContent).toContain('load');
    expect(report.textContent).toContain('/tasks');
    // A row names one object: the singular.
    expect(report.textContent).toContain('Jobload');
    expect(report.textContent).toContain('Workflowdaily');
    expect(report.textContent).not.toContain('Jobs');
    expect(report.textContent).not.toContain('lake');
    expect(calls()).toHaveLength(1);
    fireEvent.click(screen.getByTestId('project-import-apply'));
    await screen.findByTestId('project-import-result');
    const write = calls()[1];
    expect(write?.url).toContain('dry_run=false');
    expect(write?.url).toContain('expected=abc123');
    expect(write?.url).toContain('start_schedules=false');
    expect(new Headers(write?.init.headers).get('Content-Type')).toBe('application/zip');
  });

  it('something missing: named, and nothing can be imported; another choice drops the plan', async () => {
    stubFetch([
      {
        match: /dry_run=true/u,
        body: {
          ...PLAN,
          applicable: false,
          missing: [{ reference: '@{bucket:raw}', reason: 'not found', cited_by: ['job load'] }],
        },
      },
    ]);
    render();
    chooseFile();
    fireEvent.click(screen.getByTestId('project-import-plan'));
    await screen.findByTestId('project-import-report');
    expect(screen.getByTestId('project-import-report').textContent).toContain('Bucket: raw — not found');
    expect((screen.getByTestId('project-import-apply') as HTMLButtonElement).disabled).toBe(true);
    fireEvent.click(screen.getByTestId('project-import-start'));
    await waitFor(() => expect(screen.queryByTestId('project-import-report')).toBeNull());
  });

  it('gives the kinds words and keeps the word it does not know', async () => {
    stubFetch([
      {
        match: /summary=true$/u,
        body: { counts: { job: 2 }, left_out: { secret_value: 1, job_not_readable: 3, something_new: 4 } },
      },
    ]);
    render();
    fireEvent.click(screen.getByTestId('project-export-open'));
    const summary = await screen.findByTestId('project-export-summary');
    expect(summary.textContent).toContain('Secret values: 1');
    expect(summary.textContent).toContain('Jobs you may not read: 3');
    expect(summary.textContent).toContain('something_new: 4');
    expect(summary.textContent).not.toContain('secret_value');
  });

  it('shows the values of an update on demand, long ones cut with the whole text one click away', async () => {
    const long = `select ${'x, '.repeat(200)}END`;
    stubFetch([
      {
        match: /dry_run=true/u,
        body: {
          ...PLAN,
          changes: [
            {
              kind: 'job',
              name: 'load',
              action: 'update',
              fields: [{ path: '/options/query', before: 'select 1', after: long }, { path: '/description' }],
            },
          ],
        },
      },
    ]);
    render();
    chooseFile();
    fireEvent.click(screen.getByTestId('project-import-plan'));
    const values = (await screen.findByTestId('project-import-values')) as HTMLDetailsElement;
    expect(values.open).toBe(false);
    expect(values.textContent).toContain('select 1');
    expect(values.textContent).not.toContain('END');
    fireEvent.click(screen.getByText('Show all'));
    expect(values.textContent).toContain('END');
  });

  it('after an import, reading the plan again shows the new plan', async () => {
    stubFetch([
      { match: /dry_run=true/u, body: PLAN },
      {
        match: /dry_run=false/u,
        body: { complete: false, items: [{ kind: 'job', name: 'load', outcome: 'refused', error: 'quota' }] },
      },
    ]);
    render();
    chooseFile();
    fireEvent.click(screen.getByTestId('project-import-plan'));
    await screen.findByTestId('project-import-report');
    fireEvent.click(screen.getByTestId('project-import-apply'));
    await screen.findByTestId('project-import-result');
    fireEvent.click(screen.getByTestId('project-import-plan'));
    await screen.findByTestId('project-import-report');
    expect(screen.queryByTestId('project-import-result')).toBeNull();
    expect(screen.getByTestId('project-import-apply')).toBeTruthy();
  });

  it('lists what must exist one per line, with the kind in words', async () => {
    stubFetch([
      {
        match: /summary=true$/u,
        body: {
          requires: [
            '@{identity:alimentation}',
            '@{instance-type:D1\\}v1}',
            '@{external-job:other/load\\/daily}',
            '@{?secret:1}',
          ],
        },
      },
    ]);
    render();
    fireEvent.click(screen.getByTestId('project-export-open'));
    const list = await screen.findByTestId('project-export-requires');
    expect([...list.querySelectorAll('li')].map((line) => line.textContent)).toEqual([
      'Identity: alimentation',
      'Instance type: D1}v1',
      'Job: other/load/daily (another project)',
      'Secret without a name (no. 1)',
    ]);
  });

  it('names the downloaded file after the project, an accented letter keeping its letter', async () => {
    stubFetch([
      { match: /summary=true$/u, body: {} },
      { match: /\/export$/u, body: 'zip' },
    ]);
    const click = vi.spyOn(HTMLAnchorElement.prototype, 'click').mockImplementation(() => {});
    URL.createObjectURL = vi.fn(() => 'blob:mock');
    URL.revokeObjectURL = vi.fn();
    render([], 'Entrepôt du commerce');
    fireEvent.click(screen.getByTestId('project-export-open'));
    fireEvent.click(await screen.findByTestId('project-export-download'));
    await waitFor(() => expect(click).toHaveBeenCalled());
    expect((click.mock.contexts[0] as HTMLAnchorElement).download).toBe(
      'Entrepot-du-commerce-definitions.zip',
    );
    click.mockRestore();
  });
});
