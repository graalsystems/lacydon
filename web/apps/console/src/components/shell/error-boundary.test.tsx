// SPDX-License-Identifier: Apache-2.0
import { ApiError } from '@graal/api';
import { screen } from '@testing-library/react';
import { afterEach, beforeAll, describe, expect, it, vi } from 'vitest';
import i18n from '@/i18n';
import { renderWithProviders } from '@/test/render';
import { AppErrorBoundary, ErrorFallback } from './error-boundary';

const reportClientError = vi.hoisted(() => vi.fn());
vi.mock('@/lib/client-errors', () => ({ reportClientError }));

const TRACE = '0af7651916cd43dd8448eb211c80319c';

function Boom({ error }: { error: unknown }): never {
  throw error;
}

afterEach(() => vi.restoreAllMocks());

describe('frontière d’erreur', () => {
  beforeAll(() => i18n.changeLanguage('fr'));

  it('message traduit, référence de l’API si elle existe, bouton Réessayer si fourni', () => {
    const onRetry = vi.fn();
    renderWithProviders(<ErrorFallback error={new ApiError(500, { traceId: TRACE })} onRetry={onRetry} />);
    expect(screen.getByRole('alert').textContent).toContain('Cet écran a rencontré une erreur');
    expect(screen.getByTestId('problem-reference').textContent).toContain('0af76519');
    screen.getByRole('button', { name: 'Réessayer' }).click();
    expect(onRetry).toHaveBeenCalledOnce();
  });

  it('une erreur hors API n’a pas de référence', () => {
    renderWithProviders(<ErrorFallback error={new TypeError('x is undefined')} />);
    expect(screen.getByRole('alert')).toBeTruthy();
    expect(screen.queryByTestId('problem-reference')).toBeNull();
    expect(screen.queryByRole('button', { name: 'Réessayer' })).toBeNull();
  });

  it('AppErrorBoundary remplace un arbre qui lève par la vue d’erreur', () => {
    // React journalise l'erreur attrapée sur console.error : on la tait le temps du test.
    vi.spyOn(console, 'error').mockImplementation(() => undefined);
    const onError = vi.fn();
    renderWithProviders(
      <AppErrorBoundary onError={onError}>
        <Boom error={new ApiError(502, {}, undefined, undefined, TRACE)} />
      </AppErrorBoundary>,
    );
    expect(screen.getByTestId('error-boundary')).toBeTruthy();
    expect(screen.getByTestId('problem-reference').textContent).toContain('0af76519');
    expect(onError).toHaveBeenCalledOnce();
  });

  it('l’erreur attrapée est rapportée à graal-api comme « render »', () => {
    vi.spyOn(console, 'error').mockImplementation(() => undefined);
    reportClientError.mockClear();
    const error = new TypeError('x is undefined');
    renderWithProviders(
      <AppErrorBoundary>
        <Boom error={error} />
      </AppErrorBoundary>,
    );
    expect(reportClientError).toHaveBeenCalledWith('render', error);
  });
});
