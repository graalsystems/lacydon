// SPDX-License-Identifier: Apache-2.0
import { screen } from '@testing-library/react';
import { describe, expect, it } from 'vitest';
import { renderWithProviders } from '@/test/render';
import { RunDeliveryTimeline } from './run-delivery-timeline';

describe('frise de livraison d’un run (ADR 0085)', () => {
  it('rien pour un run sans livraison (cluster, device kubeconfig)', () => {
    renderWithProviders(<RunDeliveryTimeline delivery={undefined} runStatus="running" />);
    expect(screen.queryByTestId('run-delivery')).toBeNull();
  });

  it('livré et terminé : cinq étapes faites, aucune erreur', () => {
    renderWithProviders(
      <RunDeliveryTimeline
        delivery={{ state: 'accepted', at: new Date().toISOString() }}
        runStatus="succeeded"
      />,
    );
    const steps = screen.getByTestId('run-delivery-steps').querySelectorAll('li');
    expect([...steps].map((step) => step.getAttribute('data-step-state'))).toEqual([
      'done',
      'done',
      'done',
      'done',
      'done',
    ]);
    expect(screen.getByTestId('run-delivery').textContent).toContain('Queued');
    expect(screen.getByTestId('run-delivery').textContent).toContain('Finished');
    expect(screen.queryByTestId('run-delivery-failure')).toBeNull();
  });

  it('en cours : l’étape courante porte aria-current', () => {
    renderWithProviders(<RunDeliveryTimeline delivery={{ state: 'accepted' }} runStatus="running" />);
    const current = screen.getByTestId('run-delivery-steps').querySelector('[aria-current="step"]');
    expect(current?.getAttribute('data-step')).toBe('running');
  });

  it('expiré : la raison est traduite et le code reste lisible', () => {
    renderWithProviders(
      <RunDeliveryTimeline
        delivery={{ state: 'expired', at: new Date().toISOString(), reason: 'RUN_EXPIRED' }}
        runStatus="failed"
      />,
    );
    expect(screen.getByTestId('run-delivery').getAttribute('data-state')).toBe('expired');
    expect(screen.getByTestId('run-delivery-failure').textContent).toContain('deadline');
    expect(screen.getByTestId('run-delivery-reason').textContent).toContain('RUN_EXPIRED');
    expect(screen.getByTestId('run-delivery-reason').textContent).toContain('Deadline passed');
  });

  it('une raison inconnue est affichée telle quelle', () => {
    renderWithProviders(
      <RunDeliveryTimeline
        delivery={{ state: 'rejected', reason: 'POLICY_GPU_DENIED' }}
        runStatus="failed"
      />,
    );
    expect(screen.getByTestId('run-delivery-reason').textContent).toBe('Reason: POLICY_GPU_DENIED');
  });
});
