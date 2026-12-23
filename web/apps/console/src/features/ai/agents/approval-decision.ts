// SPDX-License-Identifier: Apache-2.0
import { ApiError } from '@graal/api';

/**
 * Deciding an agent approval (`POST /approvals/{id}/approve|reject`) requires a person
 * RE-AUTHENTICATED less than 5 minutes ago (token `auth_time`, `AgentGovernanceManager`):
 * otherwise 401 `REAUTHENTICATION_REQUIRED`. The console then restarts the realm sign-in
 * (`prompt=login`, `max_age=0`, `auth-service.ts#reauthenticate`) and REPLAYS the decision on return.
 *
 * The pending decision goes through the Keycloak round trip in `sessionStorage` (the tab, not the
 * workstation), and not in the URL: a `returnTo` carrying a query is not reapplied by
 * `/callback` (known pitfall, the console's CLAUDE.md). It is only valid for THIS approval, and for
 * 10 minutes: a forgotten decision is never replayed hours later.
 */
export type Decision = 'approve' | 'reject';
export type PendingDecision = {
  tenantId: string;
  approvalId: string;
  decision: Decision;
  comment: string;
  /** Epoch en millisecondes. */
  at: number;
};

const KEY = 'graal.ai.pending-decision';
export const PENDING_DECISION_TTL_MS = 10 * 60_000;

export const isReauthenticationRequired = (error: unknown): boolean =>
  error instanceof ApiError && error.status === 401 && error.code === 'REAUTHENTICATION_REQUIRED';

function store(): Storage | null {
  try {
    return window.sessionStorage;
  } catch {
    return null;
  }
}

export function savePendingDecision(pending: PendingDecision): void {
  store()?.setItem(KEY, JSON.stringify(pending));
}

/** The pending decision for THIS approval (then forgotten), or `undefined`. */
export function takePendingDecision(
  tenantId: string,
  approvalId: string,
  now: number = Date.now(),
): PendingDecision | undefined {
  const storage = store();
  const raw = storage?.getItem(KEY);
  if (!raw) return undefined;
  try {
    const parsed = JSON.parse(raw) as Partial<PendingDecision>;
    if (parsed.tenantId !== tenantId || parsed.approvalId !== approvalId) return undefined;
    storage?.removeItem(KEY);
    if (parsed.decision !== 'approve' && parsed.decision !== 'reject') return undefined;
    if (typeof parsed.at !== 'number' || now - parsed.at > PENDING_DECISION_TTL_MS) return undefined;
    return {
      tenantId,
      approvalId,
      decision: parsed.decision,
      comment: typeof parsed.comment === 'string' ? parsed.comment : '',
      at: parsed.at,
    };
  } catch {
    storage?.removeItem(KEY);
    return undefined;
  }
}

export type DecisionOutcome<T> = { kind: 'decided'; result: T } | { kind: 'reauthenticating' };

/**
 * The complete action: decide; on 401 `REAUTHENTICATION_REQUIRED`, remember the decision then
 * restart the sign-in (the page goes to Keycloak and comes back). Any other error is propagated as
 * is to the screen.
 */
export async function decideOrReauthenticate<T>({
  pending,
  decide,
  reauthenticate,
}: {
  pending: Omit<PendingDecision, 'at'>;
  decide: () => Promise<T>;
  reauthenticate: () => Promise<void>;
}): Promise<DecisionOutcome<T>> {
  try {
    return { kind: 'decided', result: await decide() };
  } catch (error) {
    if (!isReauthenticationRequired(error)) throw error;
    savePendingDecision({ ...pending, at: Date.now() });
    await reauthenticate();
    return { kind: 'reauthenticating' };
  }
}
