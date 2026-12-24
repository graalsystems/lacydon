// SPDX-License-Identifier: Apache-2.0
import { useEffect, useState } from 'react';
import { useTranslation } from 'react-i18next';
import { Wordmark } from '@/components/brand/logo';
import { Button } from '@/components/ui/button';
import { Spinner } from '@/components/ui/spinner';

export type CallbackState = 'pending' | 'failed';

/**
 * Waiting screen for the return from the identity provider. It does nothing itself: the route
 * `/callback` exchanges the code for the tokens then navigates. This screen only exists to avoid
 * showing a blank page during the exchange, and to offer a way out when it fails.
 */
export function CallbackPage({ state, onRetry }: { state: CallbackState; onRetry: () => void }) {
  const { t } = useTranslation();
  // Under a second, a flickering spinner is more annoying than useful.
  const [visible, setVisible] = useState(false);
  useEffect(() => {
    const timer = window.setTimeout(() => setVisible(true), 200);
    return () => window.clearTimeout(timer);
  }, []);

  return (
    <div className="flex min-h-svh flex-col items-center justify-center gap-6 bg-background px-6">
      <Wordmark withTagline className="h-9 text-foreground" />
      <div
        className="flex min-h-24 w-full max-w-90 flex-col items-center gap-3 rounded-xl border bg-surface-1 p-6 text-center"
        role="status"
        aria-live="polite"
        data-callback-state={state}
      >
        {state === 'pending' ? (
          visible && (
            <>
              <Spinner className="text-muted-foreground" />
              <p className="text-control text-muted-foreground">{t('callback.pending')}</p>
            </>
          )
        ) : (
          <>
            <h1 className="text-lg font-semibold tracking-tight text-foreground">
              {t('callback.failedTitle')}
            </h1>
            <p className="text-control text-muted-foreground">{t('callback.failed')}</p>
            <Button variant="outline" size="sm" onClick={onRetry}>
              {t('callback.retry')}
            </Button>
          </>
        )}
      </div>
    </div>
  );
}
