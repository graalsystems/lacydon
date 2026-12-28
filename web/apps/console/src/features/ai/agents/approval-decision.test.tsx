// SPDX-License-Identifier: Apache-2.0
import { ApiError } from '@graal/api';
import { act, fireEvent, screen, waitFor } from '@testing-library/react';
import type * as Router from '@tanstack/react-router';
import type { ReactNode } from 'react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import type { ContractUser } from '@/api/contract';
import { currentUserQuery, permissionsQuery } from '@/api/queries';
import { PermissionsProvider } from '@/components/patterns/permissions-provider';
import { createTestQueryClient, renderWithProviders } from '@/test/render';
import { agentsQuery, approvalQuery, type AgentApproval, type AgentSummary } from './agents-api';
import {
  decideOrReauthenticate,
  isReauthenticationRequired,
  PENDING_DECISION_TTL_MS,
  savePendingDecision,
  takePendingDecision,
} from './approval-decision';
import { ApprovalDetailPage } from './agents-pages';

const reauthenticate = vi.hoisted(() => vi.fn(async () => undefined));
vi.mock('@/auth/auth-service', () => ({ reauthenticate }));
vi.mock('@/auth/auth-store', () => ({
  useSession: () => ({
    tenantId: 'energie-demo',
    realm: 'energie-demo',
    user: { name: 'C', email: '', initials: 'C' },
    accessToken: 't',
    expiresAt: 0,
  }),
}));
vi.mock('@tanstack/react-router', async (importOriginal) => ({
  ...(await importOriginal<typeof Router>()),
  useNavigate: () => vi.fn(),
  Link: ({ to, children }: { to: string; children: ReactNode }) => <a href={to}>{children}</a>,
}));

const TENANT = 'energie-demo';
const PROJECT = 'prj_conso';
const APPROVAL = {
  id: 'apr_delete_job',
  principal_id: 'agent-mcp',
  operation_id: 'deleteJobById',
  method: 'DELETE',
  path: '/api/v1/jobs/job_meteo_backfill',
  project_id: PROJECT,
  status: 'pending',
  summary: 'Supprimer le job.',
  body: null,
};
const REAUTH = { code: 'REAUTHENTICATION_REQUIRED', message: 'Sign in again' };

type Call = { url: string; method: string; body: string | undefined };
let calls: Call[] = [];

/** `fetch` by method + path; `decide` says what the decision answers. */
function stub(decide: () => Response) {
  calls = [];
  // What the backend returns on RE-READ after a successful decision: the decided state.
  let current: Record<string, unknown> = APPROVAL;
  vi.stubGlobal(
    'fetch',
    vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
      const url = new URL(String(input), 'http://localhost').pathname;
      const method = init?.method ?? 'GET';
      calls.push({ url, method, body: typeof init?.body === 'string' ? init.body : undefined });
      const ok = (body: unknown, status = 200) =>
        new Response(JSON.stringify(body), { status, headers: { 'Content-Type': 'application/json' } });
      if (method === 'POST' && /\/approve$/u.test(url)) {
        const response = decide();
        if (response.ok) current = (await response.clone().json()) as Record<string, unknown>;
        return response;
      }
      if (/\/approvals\/apr_delete_job$/u.test(url)) return ok(current);
      if (/\/agents$/u.test(url)) return ok([{ principal_id: 'agent-mcp', name: 'agent-mcp' }]);
      if (/\/me$/u.test(url)) return ok({ id: 'usr_camille' });
      if (/\/permissions/u.test(url)) return ok(['/approval/decide']);
      return ok({}, 404);
    }),
  );
}

/**
 * The cache as the screen finds it once loaded: the approval, the agents, `/me` and the permissions
 * on the project. The screen is therefore armed FROM the first render.
 *
 * Without this, the "Approve" button was only armed at the end of a chain of serial requests
 * (`/me` → `/permissions` → `Can`), notified by `setTimeout` (TanStack Query) then rendered by React's
 * scheduler, which a `waitFor` awaited against a 1 s clock deadline: ~210 ms
 * cold on a free core, more than a second on loaded CI (91 jsdom environments), hence
 * "expected true to be false" on `disabled`. This test exercises re-authentication, not the
 * loading of permissions (covered by `can.test.tsx`).
 */
function loadedClient(approval: Record<string, unknown> = APPROVAL) {
  const client = createTestQueryClient();
  client.setQueryData(approvalQuery(TENANT, APPROVAL.id).queryKey, approval as AgentApproval);
  client.setQueryData(agentsQuery(TENANT).queryKey, [
    { principal_id: 'agent-mcp', name: 'agent-mcp' },
  ] as AgentSummary[]);
  client.setQueryData(currentUserQuery(TENANT).queryKey, { id: 'usr_camille' } as ContractUser);
  client.setQueryData(permissionsQuery(TENANT, 'project', PROJECT, 'user', 'usr_camille').queryKey, [
    '/approval/decide',
  ]);
  return client;
}

const render = () =>
  renderWithProviders(
    <PermissionsProvider tenantId={TENANT}>
      <ApprovalDetailPage tenantId={TENANT} projectId={PROJECT} approvalId="apr_delete_job" />
    </PermissionsProvider>,
    { client: loadedClient() },
  );

/** A promise kept by a test event, never by the clock. */
function signal<T = void>() {
  let resolve!: (value: T) => void;
  const promise = new Promise<T>((done) => {
    resolve = done;
  });
  return { promise, resolve };
}

beforeEach(() => {
  window.sessionStorage.clear();
  reauthenticate.mockClear();
});
afterEach(() => vi.unstubAllGlobals());

describe('deciding an approval: the rule', () => {
  it('only the 401 REAUTHENTICATION_REQUIRED triggers signing in again', () => {
    expect(isReauthenticationRequired(new ApiError(401, REAUTH))).toBe(true);
    expect(isReauthenticationRequired(new ApiError(401, { code: 'UNAUTHORIZED' }))).toBe(false);
    expect(isReauthenticationRequired(new ApiError(403, REAUTH))).toBe(false);
  });

  it('on 401, the decision is remembered THEN sign-in restarted; another error is surfaced', async () => {
    const reauth = vi.fn(async () => undefined);
    const outcome = await decideOrReauthenticate({
      pending: { tenantId: TENANT, approvalId: 'apr_1', decision: 'reject', comment: 'non' },
      decide: () => Promise.reject(new ApiError(401, REAUTH)),
      reauthenticate: reauth,
    });
    expect(outcome).toEqual({ kind: 'reauthenticating' });
    expect(reauth).toHaveBeenCalledOnce();
    expect(takePendingDecision(TENANT, 'apr_1')).toMatchObject({ decision: 'reject', comment: 'non' });

    const conflict = new ApiError(409, { code: 'APPROVAL_NOT_PENDING' });
    await expect(
      decideOrReauthenticate({
        pending: { tenantId: TENANT, approvalId: 'apr_1', decision: 'approve', comment: '' },
        decide: () => Promise.reject(conflict),
        reauthenticate: reauth,
      }),
    ).rejects.toBe(conflict);
    expect(takePendingDecision(TENANT, 'apr_1')).toBeUndefined();
  });

  it('the remembered decision holds only for THIS approval, once, and 10 minutes', () => {
    const at = Date.now();
    savePendingDecision({ tenantId: TENANT, approvalId: 'apr_1', decision: 'approve', comment: '', at });
    expect(takePendingDecision(TENANT, 'apr_2')).toBeUndefined();
    expect(takePendingDecision(TENANT, 'apr_1')).toBeDefined();
    expect(takePendingDecision(TENANT, 'apr_1')).toBeUndefined();
    savePendingDecision({ tenantId: TENANT, approvalId: 'apr_1', decision: 'approve', comment: '', at });
    expect(takePendingDecision(TENANT, 'apr_1', at + PENDING_DECISION_TTL_MS + 1)).toBeUndefined();
  });
});

describe('approval screen: re-authentication then replay', () => {
  it('Approve with a too-old token restarts the realm sign-in, back to the page', async () => {
    stub(
      () =>
        new Response(JSON.stringify(REAUTH), {
          status: 401,
          headers: { 'Content-Type': 'application/json' },
        }),
    );
    render();
    // Permissions cached: the button is armed from the first render, without waiting.
    const approve = screen.getByTestId('approval-approve');
    expect(approve.hasAttribute('disabled')).toBe(false);
    window.history.replaceState(null, '', '/energie-demo/approvals/apr_delete_job?tab=history#decision');
    fireEvent.click(approve);
    screen.getByTestId('approval-form');
    fireEvent.change(document.querySelector('#field-comment')!, { target: { value: 'Job obsolète' } });
    // Decision → 401 → sign-in restarted: we await THIS call, not a duration.
    const asked = signal();
    reauthenticate.mockImplementationOnce(async () => {
      asked.resolve();
      return undefined;
    });
    fireEvent.click(screen.getByTestId('approval-form-submit'));
    await act(() => asked.promise);
    expect(reauthenticate).toHaveBeenCalledOnce();
    expect(reauthenticate).toHaveBeenCalledWith({
      tenantId: TENANT,
      realm: TENANT,
      returnTo: '/energie-demo/approvals/apr_delete_job?tab=history#decision',
    });
    expect(JSON.parse(window.sessionStorage.getItem('graal.ai.pending-decision') ?? '{}')).toMatchObject({
      approvalId: 'apr_delete_job',
      decision: 'approve',
      comment: 'Job obsolète',
    });
    // No error displayed: it is a step of the action, not a failure.
    expect(screen.queryByTestId('approval-error')).toBeNull();
  });

  it('on return, the decision is replayed on its own, without a new click, and the page switches to “Approuvée”', async () => {
    savePendingDecision({
      tenantId: TENANT,
      approvalId: 'apr_delete_job',
      decision: 'approve',
      comment: 'Job obsolète',
      at: Date.now(),
    });
    const decided = signal();
    stub(() => {
      decided.resolve();
      return new Response(
        JSON.stringify({
          ...APPROVAL,
          status: 'approved',
          decided_by: 'usr_camille',
          comment: 'Job obsolète',
        }),
        {
          status: 200,
          headers: { 'Content-Type': 'application/json' },
        },
      );
    });
    // The replay starts by itself at mount: we await the decision received by the API, not a duration;
    // only the cache update and its render then remain.
    render();
    await act(() => decided.promise);
    await waitFor(() =>
      expect(screen.getByTestId('approval-status').getAttribute('data-status')).toBe('approved'),
    );
    const decisions = calls.filter((call) => call.method === 'POST');
    expect(decisions).toEqual([
      {
        url: '/api/v1/approvals/apr_delete_job/approve',
        method: 'POST',
        body: JSON.stringify({ comment: 'Job obsolète' }),
      },
    ]);
    expect(reauthenticate).not.toHaveBeenCalled();
    expect(window.sessionStorage.getItem('graal.ai.pending-decision')).toBeNull();
  });
});
