// SPDX-License-Identifier: Apache-2.0
import { createFileRoute, useNavigate, useRouter } from '@tanstack/react-router';
import { useEffect, useState } from 'react';
import { completeSignIn } from '@/auth/auth-service';
import { setSession } from '@/auth/auth-store';
import { returnAddress } from '@/auth/return-to';
import { CallbackPage, type CallbackState } from '@/features/auth/callback-page';

/**
 * Return from the identity provider: exchange of the authorization code for tokens
 * (PKCE S256), then navigation to the target saved in the OIDC `state`.
 *
 * A route distinct from /silent-callback: a silent renewal iframe that landed here
 * would consume the same code a second time ("Code already used").
 */
export const Route = createFileRoute('/callback')({ component: CallbackRoute });

function CallbackRoute() {
  const navigate = useNavigate();
  const { history } = useRouter();
  const [state, setState] = useState<CallbackState>('pending');

  useEffect(() => {
    let cancelled = false;
    void (async () => {
      try {
        const { session, returnTo } = await completeSignIn();
        if (cancelled) return;
        setSession(session);
        const target = returnAddress(returnTo);
        // The history takes the address as it is, query and hash included. `navigate` would read a
        // query inside `to` as part of the path, and a `$` segment of an `href` as a parameter.
        history.replace(!target || target === '/' ? `/${session.tenantId}/overview` : target);
      } catch {
        if (!cancelled) setState('failed');
      }
    })();
    return () => {
      cancelled = true;
    };
  }, [history]);

  return <CallbackPage state={state} onRetry={() => void navigate({ to: '/login', replace: true })} />;
}
