// SPDX-License-Identifier: Apache-2.0
import { useEffect, useRef } from 'react';
import { useTranslation } from 'react-i18next';
import { useSession } from '@/auth/auth-store';
import { PageHeader, ResourceState } from '@/components/patterns';
import { runtimeEnv } from '@/lib/env';
import { apiDocsUrl, sessionMessage, isReadyMessage } from './api-docs-session';

/**
 * Interactive API documentation (debt 24, decision D3 of 2026-10-27). The page comes from graal-api
 * (`GET {apiUrl}/docs`: embedded Swagger UI, no CDN, CSP `default-src 'none'`) and is displayed here in
 * a SAME-origin frame (ADR 0006). The contract it reads is behind a token: the console passes
 * it the session by `postMessage` (target = its own origin, never `*`), on its "ready" signal and
 * on each token renewal. The token does not leave the origin and goes neither into the URL nor into
 * storage.
 *
 * In mock mode (MSW), graal-api is not there: the page says "feature unavailable" instead
 * of embedding the console in its own frame (Vite SPA fallback).
 */
export function ApiDocsPage({ tenantId }: { tenantId: string }) {
  const { t, i18n } = useTranslation();
  const session = useSession();
  const frame = useRef<HTMLIFrameElement>(null);
  const env = runtimeEnv();
  const token = session?.tenantId === tenantId ? session.accessToken : '';
  const lang = i18n.resolvedLanguage === 'fr' ? 'fr' : 'en';

  useEffect(() => {
    if (env.mocks || !token) return;
    const send = () =>
      frame.current?.contentWindow?.postMessage(
        sessionMessage(token, tenantId, lang),
        window.location.origin,
      );
    const onMessage = (event: MessageEvent) => {
      if (event.source === frame.current?.contentWindow && isReadyMessage(event, window.location.origin))
        send();
    };
    window.addEventListener('message', onMessage);
    // Token renewed while the page is already ready: it receives it right away.
    send();
    return () => window.removeEventListener('message', onMessage);
  }, [env.mocks, token, tenantId, lang]);

  return (
    <div className="flex h-full min-h-0 flex-col" data-testid="api-docs">
      <div className="px-6 pt-5 pb-3">
        <PageHeader title={t('apiDocs.title')} description={t('apiDocs.subtitle')} />
      </div>
      {env.mocks ? (
        <ResourceState kind="unavailable" description={t('apiDocs.unavailable')} />
      ) : (
        <iframe
          ref={frame}
          src={apiDocsUrl(env.apiUrl)}
          title={t('apiDocs.frameTitle')}
          className="min-h-0 w-full flex-1 border-t bg-background"
          referrerPolicy="no-referrer"
          data-testid="api-docs-frame"
        />
      )}
    </div>
  );
}
