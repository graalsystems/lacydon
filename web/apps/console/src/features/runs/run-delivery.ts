// SPDX-License-Identifier: Apache-2.0
/**
 * Delivery state of a run sent to a device in agent mode (ADR 0085, protocol v1 §4).
 *
 * Contract: `JobRun.delivery` = `RunDelivery {state, at, reason?}` (`merged.yaml`, lot E1),
 * read-only; absent for a run on a cluster or on a `kubeconfig` device, which then shows nothing
 * more. Tolerated besides the contract enum: `sent` (name of the
 * `device_message.state` column, = published) and `duplicate` (ack of an already known `run_id`, = accepted).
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

/** The five steps of the timeline, in order. */
export const DELIVERY_STEPS = ['queued', 'published', 'accepted', 'running', 'finished'] as const;
export type DeliveryStep = (typeof DELIVERY_STEPS)[number];

export type StepState = 'done' | 'current' | 'todo' | 'failed';

export type DeliveryView = {
  steps: { id: DeliveryStep; state: StepState }[];
  /** Delivery failure (refused, expired, withdrawn): the timeline stops, the reason is given. */
  failure: Exclude<DeliveryState, 'queued' | 'published' | 'accepted'> | undefined;
};

const TERMINAL = new Set(['succeeded', 'failed', 'cancelled', 'skipped']);

/**
 * The timeline of a run: delivery (`delivery.state`) leads up to "accepted", the run status
 * (`queued`/`running`/terminal, already normalized by `toUiRun`) takes over. A finished or running
 * run has necessarily been accepted, even if the ack was lost (the device resends its statuses). A run
 * delivered then failed (exit code) strikes out "finished".
 *
 * Failures: `rejected` = received then refused by the device (its local policy) → cross on
 * "accepted"; `expired` (`not_after` deadline passed, almost always for lack of a link) and
 * `withdrawn` (canceled before sending) → cross on "sent".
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

/** Known reasons (protocol v1, `graal_edge_agent` agent): translated; any other is shown as is. */
export const DELIVERY_REASONS = [
  'RUN_EXPIRED',
  'RUN_REJECTED',
  'RUN_KILLED',
  'POLICY_REGISTRY_DENIED',
  // Example from the description of `RunDelivery.reason` in the contract; the agent emits POLICY_REGISTRY_DENIED.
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
