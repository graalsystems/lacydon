// SPDX-License-Identifier: Apache-2.0
import { useEffect, useRef } from 'react';
import { useTranslation } from 'react-i18next';
import { useSession } from '@/auth/auth-store';
import { PageHeader, ResourceState } from '@/components/patterns';
import { runtimeEnv } from '@/lib/env';
import { apiDocsUrl, sessionMessage, isReadyMessage } from './api-docs-session';

/**
 * Documentation interactive de l'API (dette 24, décision D3 du 2026-10-27). La page vient de graal-api
 * (`GET {apiUrl}/docs` : Swagger UI embarqué, aucun CDN, CSP `default-src 'none'`) et s'affiche ici dans
 * un cadre de MÊME origine (ADR 0006). Le contrat qu'elle lit est derrière un jeton : la console lui
 * passe la session par `postMessage` (cible = sa propre origine, jamais `*`), à son signal « prête » et
 * à chaque renouvellement du jeton. Le jeton ne quitte pas l'origine et n'entre ni dans l'URL ni dans
 * un stockage.
 *
 * En mode maquette (MSW), graal-api n'est pas là : la page dit « fonction indisponible » au lieu
 * d'embarquer la console dans son propre cadre (repli SPA de Vite).
 */
export function ApiDocsPage({ tenantId }: { tenantId: string }) {
  const { t, i18n } = useTranslation();
  const session = useSession();
  const frame = useRef<HTMLIFrameElement>(null);
  const env = runtimeEnv();
  const token = session?.tenantId === tenantId ? session.accessToken : '';
  const lang = i18n.resolvedLanguage === 'en' ? 'en' : 'fr';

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
    // Jeton renouvelé alors que la page est déjà prête : elle le reçoit tout de suite.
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
