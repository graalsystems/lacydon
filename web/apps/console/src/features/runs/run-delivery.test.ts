// SPDX-License-Identifier: Apache-2.0
import { describe, expect, it } from 'vitest';
import { deliveryState, deliveryView, isKnownReason } from './run-delivery';

const states = (view: ReturnType<typeof deliveryView>) => view.steps.map((step) => step.state);

describe('delivery of a run on an edge site (ADR 0085)', () => {
  it('contract states, aliases tolerated, unknown ignored', () => {
    expect(deliveryState({ state: 'accepted' })).toBe('accepted');
    expect(deliveryState({ state: 'SENT' })).toBe('published');
    expect(deliveryState({ state: 'duplicate' })).toBe('accepted');
    expect(deliveryState({ state: 'n-importe' })).toBeUndefined();
    expect(deliveryState(undefined)).toBeUndefined();
  });

  it('queued → sent → accepted → running → finished', () => {
    expect(states(deliveryView('queued', 'queued'))).toEqual(['current', 'todo', 'todo', 'todo', 'todo']);
    expect(states(deliveryView('published', 'queued'))).toEqual(['done', 'current', 'todo', 'todo', 'todo']);
    expect(states(deliveryView('accepted', 'queued'))).toEqual(['done', 'done', 'current', 'todo', 'todo']);
    expect(states(deliveryView('accepted', 'running'))).toEqual(['done', 'done', 'done', 'current', 'todo']);
    expect(states(deliveryView('accepted', 'succeeded'))).toEqual(['done', 'done', 'done', 'done', 'done']);
    // Delivered then failed (exit code): the cross is on "finished", not on the delivery.
    const failed = deliveryView('accepted', 'failed');
    expect(failed.failure).toBeUndefined();
    expect(states(failed)).toEqual(['done', 'done', 'done', 'done', 'failed']);
  });

  it('a run status that has advanced wins over a lost ack', () => {
    expect(states(deliveryView('published', 'running'))).toEqual(['done', 'done', 'done', 'current', 'todo']);
  });

  it('failures: refused crosses out “accepted”; expired and withdrawn cross out “sent”', () => {
    const rejected = deliveryView('rejected', 'failed');
    expect(rejected.failure).toBe('rejected');
    expect(states(rejected)).toEqual(['done', 'done', 'failed', 'todo', 'todo']);
    expect(states(deliveryView('expired', 'failed'))).toEqual(['done', 'failed', 'todo', 'todo', 'todo']);
    expect(deliveryView('withdrawn', 'cancelled').failure).toBe('withdrawn');
  });

  it('known reasons translated, the others displayed as is', () => {
    expect(isKnownReason('RUN_EXPIRED')).toBe(true);
    expect(isKnownReason('POLICY_REGISTRY_DENIED')).toBe(true);
    expect(isKnownReason('SOMETHING_ELSE')).toBe(false);
    expect(isKnownReason(undefined)).toBe(false);
  });
});
