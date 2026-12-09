// SPDX-License-Identifier: Apache-2.0
/**
 * État de livraison d'un run envoyé à un device en mode agent (ADR 0085, protocole v1 §4).
 *
 * Contrat : `JobRun.delivery` = `RunDelivery {state, at, reason?}` (`merged.yaml`, lot E1), en
 * lecture seule ; absent pour un run sur cluster ou sur un device `kubeconfig`, qui n'affiche alors
 * rien de plus. Tolérés en plus de l'enum du contrat : `sent` (nom de la colonne
 * `device_message.state`, = publié) et `duplicate` (ack d'un `run_id` déjà connu, = accepté).
 */
export const DELIVERY_STATES = [
  'queued',
  'published',
  'accepted',
  'rejected',
  'expired',
  'withdrawn',
] as const;
export type DeliveryState = (typeof DELIVERY_STATES)[number];

export type ContractRunDelivery = { state?: string; at?: string; reason?: string };

const ALIASES: Record<string, DeliveryState> = { sent: 'published', duplicate: 'accepted' };

export function deliveryState(delivery: ContractRunDelivery | undefined): DeliveryState | undefined {
  const raw = delivery?.state?.toLowerCase();
  if (!raw) return undefined;
  if ((DELIVERY_STATES as readonly string[]).includes(raw)) return raw as DeliveryState;
  return ALIASES[raw];
}

/** Les cinq étapes de la frise, dans l'ordre. */
export const DELIVERY_STEPS = ['queued', 'published', 'accepted', 'running', 'finished'] as const;
export type DeliveryStep = (typeof DELIVERY_STEPS)[number];

export type StepState = 'done' | 'current' | 'todo' | 'failed';

export type DeliveryView = {
  steps: { id: DeliveryStep; state: StepState }[];
  /** Échec de livraison (refusé, expiré, retiré) : la frise s'arrête, la raison est dite. */
  failure: Exclude<DeliveryState, 'queued' | 'published' | 'accepted'> | undefined;
};

const TERMINAL = new Set(['succeeded', 'failed', 'cancelled', 'skipped']);

/**
 * La frise d'un run : la livraison (`delivery.state`) mène jusqu'à « accepté », le statut du run
 * (`queued`/`running`/terminal, déjà normalisé par `toUiRun`) prend la suite. Un run terminé ou en
 * cours a forcément été accepté, même si l'ack s'est perdu (le device renvoie ses statuts). Un run
 * livré puis en échec (code de sortie) barre « terminé ».
 *
 * Échecs : `rejected` = reçu puis refusé par le device (sa politique locale) → croix sur
 * « accepté » ; `expired` (échéance `not_after` passée, presque toujours faute de lien) et
 * `withdrawn` (annulé avant l'envoi) → croix sur « envoyé ».
 */
export function deliveryView(state: DeliveryState, runStatus: string | undefined): DeliveryView {
  const failure = state === 'rejected' || state === 'expired' || state === 'withdrawn' ? state : undefined;
  if (failure) {
    const at = failure === 'rejected' ? 2 : 1;
    return {
      failure,
      steps: DELIVERY_STEPS.map((id, index) => ({
        id,
        state: index < at ? 'done' : index === at ? 'failed' : 'todo',
      })),
    };
  }
  const finished = runStatus !== undefined && TERMINAL.has(runStatus);
  const reached = finished
    ? 4
    : runStatus === 'running' || runStatus === 'retrying'
      ? 3
      : state === 'accepted'
        ? 2
        : state === 'published'
          ? 1
          : 0;
  return {
    failure: undefined,
    steps: DELIVERY_STEPS.map((id, index) => ({
      id,
      state:
        index < reached
          ? 'done'
          : index === reached
            ? finished
              ? runStatus === 'failed'
                ? 'failed'
                : 'done'
              : 'current'
            : 'todo',
    })),
  };
}

/** Raisons connues (protocole v1, agent `graal_edge_agent`) : traduites ; une autre est affichée telle quelle. */
export const DELIVERY_REASONS = [
  'RUN_EXPIRED',
  'RUN_REJECTED',
  'RUN_KILLED',
  'POLICY_REGISTRY_DENIED',
  // Exemple de la description de `RunDelivery.reason` au contrat ; l'agent émet POLICY_REGISTRY_DENIED.
  'REGISTRY_NOT_ALLOWED',
  'POLICY_DIGEST_REQUIRED',
  'POLICY_TYPE_DENIED',
  'POLICY_CPU_EXCEEDED',
  'POLICY_MEMORY_EXCEEDED',
  'POLICY_TIMEOUT_EXCEEDED',
  'SPEC_INVALID',
  'UNKNOWN_KID',
  'UNKNOWN_KIND',
] as const;
export type DeliveryReason = (typeof DELIVERY_REASONS)[number];

export const isKnownReason = (reason: string | undefined): reason is DeliveryReason =>
  reason !== undefined && (DELIVERY_REASONS as readonly string[]).includes(reason);
