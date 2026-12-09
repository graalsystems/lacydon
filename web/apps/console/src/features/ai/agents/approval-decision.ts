// SPDX-License-Identifier: Apache-2.0
import { ApiError } from '@graal/api';

/**
 * Décider d'une validation d'agent (`POST /approvals/{id}/approve|reject`) exige une personne
 * RÉ-AUTHENTIFIÉE depuis moins de 5 minutes (`auth_time` du jeton, `AgentGovernanceManager`) :
 * sinon 401 `REAUTHENTICATION_REQUIRED`. La console relance alors la connexion du realm
 * (`prompt=login`, `max_age=0`, `auth-service.ts#reauthenticate`) et REJOUE la décision au retour.
 *
 * La décision en attente traverse l'aller-retour Keycloak dans `sessionStorage` (l'onglet, pas le
 * poste), et pas dans l'URL : un `returnTo` porteur d'une query n'est pas réappliqué par
 * `/callback` (piège connu, CLAUDE.md de la console). Elle ne vaut que pour CETTE validation, et
 * 10 minutes : une décision oubliée ne se rejoue jamais des heures plus tard.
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

/** La décision en attente pour CETTE validation (puis oubliée), ou `undefined`. */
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
 * Le geste complet : décider ; sur 401 `REAUTHENTICATION_REQUIRED`, mémoriser la décision puis
 * relancer la connexion (la page part chez Keycloak et revient). Toute autre erreur remonte telle
 * quelle à l'écran.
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
