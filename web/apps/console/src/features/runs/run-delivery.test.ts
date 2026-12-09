// SPDX-License-Identifier: Apache-2.0
import { describe, expect, it } from 'vitest';
import { deliveryState, deliveryView, isKnownReason } from './run-delivery';

const states = (view: ReturnType<typeof deliveryView>) => view.steps.map((step) => step.state);

describe('livraison d’un run sur un site edge (ADR 0085)', () => {
  it('états du contrat, alias tolérés, inconnu ignoré', () => {
    expect(deliveryState({ state: 'accepted' })).toBe('accepted');
    expect(deliveryState({ state: 'SENT' })).toBe('published');
    expect(deliveryState({ state: 'duplicate' })).toBe('accepted');
    expect(deliveryState({ state: 'n-importe' })).toBeUndefined();
    expect(deliveryState(undefined)).toBeUndefined();
  });

  it('en file → envoyé → accepté → en cours → terminé', () => {
    expect(states(deliveryView('queued', 'queued'))).toEqual(['current', 'todo', 'todo', 'todo', 'todo']);
    expect(states(deliveryView('published', 'queued'))).toEqual(['done', 'current', 'todo', 'todo', 'todo']);
    expect(states(deliveryView('accepted', 'queued'))).toEqual(['done', 'done', 'current', 'todo', 'todo']);
    expect(states(deliveryView('accepted', 'running'))).toEqual(['done', 'done', 'done', 'current', 'todo']);
    expect(states(deliveryView('accepted', 'succeeded'))).toEqual(['done', 'done', 'done', 'done', 'done']);
    // Livré puis en échec (code de sortie) : la croix est sur « terminé », pas sur la livraison.
    const failed = deliveryView('accepted', 'failed');
    expect(failed.failure).toBeUndefined();
    expect(states(failed)).toEqual(['done', 'done', 'done', 'done', 'failed']);
  });

  it('un statut de run qui a avancé l’emporte sur un ack perdu', () => {
    expect(states(deliveryView('published', 'running'))).toEqual(['done', 'done', 'done', 'current', 'todo']);
  });

  it('échecs : refusé barre « accepté » ; expiré et retiré barrent « envoyé »', () => {
    const rejected = deliveryView('rejected', 'failed');
    expect(rejected.failure).toBe('rejected');
    expect(states(rejected)).toEqual(['done', 'done', 'failed', 'todo', 'todo']);
    expect(states(deliveryView('expired', 'failed'))).toEqual(['done', 'failed', 'todo', 'todo', 'todo']);
    expect(deliveryView('withdrawn', 'cancelled').failure).toBe('withdrawn');
  });

  it('raisons connues traduites, les autres affichées telles quelles', () => {
    expect(isKnownReason('RUN_EXPIRED')).toBe(true);
    expect(isKnownReason('POLICY_REGISTRY_DENIED')).toBe(true);
    expect(isKnownReason('AUTRE_CHOSE')).toBe(false);
    expect(isKnownReason(undefined)).toBe(false);
  });
});
