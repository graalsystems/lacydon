// SPDX-License-Identifier: Apache-2.0
import { createFileRoute } from '@tanstack/react-router';
import { useEffect, useState } from 'react';
import { completeSilentRenew } from '@/auth/auth-service';

/**
 * Target of the hidden silent renewal iframe (`silent_redirect_uri`).
 * oidc-client-ts posts the result to the parent window: there is nothing to display, and above all
 * nothing to mount (no theme, no i18n, no query) — this page lives in a 0-pixel iframe.
 */
export const Route = createFileRoute('/silent-callback')({ component: SilentCallbackRoute });

function SilentCallbackRoute() {
  const [done, setDone] = useState<'pending' | 'ok' | 'failed'>('pending');

  useEffect(() => {
    let cancelled = false;
    void completeSilentRenew().then(
      () => !cancelled && setDone('ok'),
      () => !cancelled && setDone('failed'),
    );
    return () => {
      cancelled = true;
    };
  }, []);

  // No text: nothing here is meant to be read by a human (so nothing to translate).
  return <div hidden data-silent-renew={done} />;
}
