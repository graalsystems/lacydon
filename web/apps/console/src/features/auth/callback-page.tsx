// SPDX-License-Identifier: Apache-2.0
import { useEffect, useState } from 'react';
import { useTranslation } from 'react-i18next';
import { Wordmark } from '@/components/brand/logo';
import { Button } from '@/components/ui/button';
import { Spinner } from '@/components/ui/spinner';

export type CallbackState = 'pending' | 'failed';

/**
 * Écran d'attente du retour du fournisseur d'identité. Il ne fait rien lui-même : la route
 * `/callback` échange le code contre les jetons puis navigue. Cet écran n'existe que pour ne pas
 * montrer une page blanche pendant l'échange, et pour offrir une sortie quand il échoue.
 */
export function CallbackPage({ state, onRetry }: { state: CallbackState; onRetry: () => void }) {
  const { t } = useTranslation();
  // Sous la seconde, un spinner qui clignote est plus dérangeant qu'utile.
  const [visible, setVisible] = useState(false);
  useEffect(() => {
    const timer = window.setTimeout(() => setVisible(true), 200);
    return () => window.clearTimeout(timer);
  }, []);

  return (
    <div className="flex min-h-svh flex-col items-center justify-center gap-6 bg-background px-6">
      <Wordmark className="h-7 text-foreground" />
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
