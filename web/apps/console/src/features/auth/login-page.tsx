// SPDX-License-Identifier: Apache-2.0
import { ApiError } from '@graal/api';
import { useState, type FormEvent } from 'react';
import { useTranslation } from 'react-i18next';
import { beginSignIn } from '@/auth/auth-service';
import { cachedDomain, lookupRealm } from '@/auth/realm';
import { lastTenant } from '@/auth/session';
import { Wordmark } from '@/components/brand/logo';
import { Button } from '@/components/ui/button';
import { Input } from '@/components/ui/input';
import { Label } from '@/components/ui/label';
import { Spinner } from '@/components/ui/spinner';
import { hostBrand } from '@/features/branding/host-brand';
import { useDeploymentBrand } from '@/features/branding/use-deployment-brand';
import { runtimeEnv } from '@/lib/env';

/** Alias de l'IdP qui fédère le realm `admin` dans chaque realm de tenant (SharedConstants.ADMIN_IDP_ALIAS). */
const PLATFORM_ADMIN_IDP = 'admin';
const TENANT_PATTERN = /^[a-z0-9]([a-z0-9-]{0,60}[a-z0-9])?$/;

type LoginError = 'required' | 'invalid' | 'unknownTenant' | 'unreachable';

/**
 * Page de connexion. Le tenant saisi est résolu en realm Keycloak par le **lookup public**
 * (`GET /tenants/{id}?attribute=realm`), puis oidc-client-ts prend la main : un `UserManager`
 * par realm, code flow + PKCE S256 sur le client public `graal-ui`.
 * Passe « nuit électrique » (2026-10-02) : fond en aurore granuleuse (celle du site, atténuée),
 * accroche et titre en Geist 300, carte à angle droit et ombre décalée ; pied de page
 * « Hébergé sur : <infra> · <pays> » (valeurs de env.js).
 *
 * L'organisation est pré-remplie, dans cet ordre : celle de l'URL (`?tenant=`, posée par la garde d'une
 * route), celle du domaine personnalisé qui sert la page (lu avant le rendu par `prefetchHostBrand`), la
 * dernière retenue par ce navigateur (`lastTenant`, en localStorage), sinon celle de env.js.
 */
export function LoginPage({ defaultTenant, returnTo = '/' }: { defaultTenant?: string; returnTo?: string }) {
  const { t } = useTranslation();
  const env = runtimeEnv();
  const [tenant, setTenant] = useState(
    () =>
      defaultTenant ??
      cachedDomain(window.location.hostname)?.tenantId ??
      lastTenant()?.tenantId ??
      env.defaultTenant,
  );
  const [error, setError] = useState<LoginError | null>(null);
  const [pending, setPending] = useState(false);
  // Marque du domaine personnalisé (lue avant le rendu) : logo et nom à la place du sigle graal.
  // Sans marque de domaine : celle du thème de déploiement (`GRAAL_THEME_URL`), sinon le logo graal.
  const host = hostBrand();
  const deployed = useDeploymentBrand();
  const brand = host?.logoUrl || host?.brandName ? host : (deployed ?? host);
  const [logoFailed, setLogoFailed] = useState(false);
  // Le logo du thème de déploiement n'est qu'un symbole (`deploymentBrand` rend alors logo ET nom) : le nom
  // du produit s'écrit à côté. Le logo d'un domaine personnalisé reste seul, comme avant.
  const nameBesideLogo = brand === deployed && Boolean(deployed?.brandName);

  const submit = (event: FormEvent, idpHint?: string) => {
    event.preventDefault();
    const value = tenant.trim().toLowerCase();
    if (!value) return setError('required');
    if (!TENANT_PATTERN.test(value)) return setError('invalid');
    setError(null);
    setPending(true);
    void (async () => {
      try {
        const { realm } = await lookupRealm(value);
        await beginSignIn({ tenantId: value, realm, returnTo, ...(idpHint ? { idpHint } : {}) });
        // beginSignIn quitte la page (redirection vers le fournisseur d'identité) : on reste
        // en état « redirection » jusqu'à ce que le navigateur change de document.
      } catch (cause) {
        setPending(false);
        setError(cause instanceof ApiError && cause.status === 404 ? 'unknownTenant' : 'unreachable');
      }
    })();
  };

  return (
    <div className="aurora grain flex min-h-svh flex-col">
      <main className="flex flex-1 items-center justify-center px-6 py-16">
        <div className="w-full max-w-90 space-y-8">
          <div className="space-y-5">
            {brand?.logoUrl && !logoFailed && nameBesideLogo ? (
              // Comme la page de connexion de l'Agentic Platform : le symbole, puis le nom du produit.
              <span className="flex items-center gap-2.5" data-testid="login-brand">
                {/* Décoratif : le nom écrit à côté le dit déjà. */}
                <img
                  src={brand.logoUrl}
                  alt=""
                  className="h-7 w-auto max-w-40 shrink-0 object-contain"
                  data-testid="login-brand-logo"
                  referrerPolicy="no-referrer"
                  onError={() => setLogoFailed(true)}
                />
                <span
                  className="min-w-0 truncate text-lg font-semibold tracking-tight text-foreground"
                  data-testid="login-brand-name"
                >
                  {brand.brandName}
                </span>
              </span>
            ) : brand?.logoUrl && !logoFailed ? (
              <img
                src={brand.logoUrl}
                alt={brand.brandName ?? ''}
                className="h-8 max-w-full object-contain"
                data-testid="login-brand-logo"
                referrerPolicy="no-referrer"
                onError={() => setLogoFailed(true)}
              />
            ) : brand?.brandName ? (
              <span className="block text-2xl font-medium text-foreground" data-testid="login-brand-name">
                {brand.brandName}
              </span>
            ) : (
              <Wordmark className="h-8 text-foreground" />
            )}
            <p className="font-title text-3xl leading-tight font-light tracking-[-0.03em] text-balance text-foreground">
              {t('login.tagline')}
            </p>
          </div>

          <div className="card-offset space-y-6 border bg-surface-1 p-6">
            <div className="space-y-1">
              <h1 className="text-xl font-light text-foreground">{t('login.title')}</h1>
              <p className="text-control text-muted-foreground">{t('login.subtitle')}</p>
            </div>

            <form className="space-y-4" onSubmit={(event) => submit(event)} noValidate>
              <div className="space-y-1.5">
                <Label htmlFor="tenant">{t('login.tenantLabel')}</Label>
                <Input
                  id="tenant"
                  name="tenant"
                  value={tenant}
                  autoComplete="organization"
                  autoCapitalize="none"
                  spellCheck={false}
                  placeholder={t('login.tenantPlaceholder')}
                  aria-invalid={error !== null}
                  aria-describedby="tenant-hint"
                  onChange={(event) => {
                    setTenant(event.target.value);
                    setError(null);
                  }}
                />
                <p
                  id="tenant-hint"
                  className={error ? 'text-2xs text-danger-text' : 'text-2xs text-subtle-foreground'}
                >
                  {error ? t(`login.${error}`) : t('login.tenantHint')}
                </p>
              </div>

              <Button type="submit" className="w-full" disabled={pending}>
                {pending && <Spinner />}
                {pending ? t('login.redirecting') : t('login.continue')}
              </Button>
              {/* Lien secondaire, pas un second bouton : le libellé est long, il doit pouvoir passer à la
                  ligne dans la carte (le `whitespace-nowrap` du bouton le faisait déborder, 2026-11-03). */}
              <Button
                type="button"
                variant="ghost"
                size="sm"
                className="h-auto w-full py-1.5 text-xs font-normal whitespace-normal text-muted-foreground hover:text-foreground"
                disabled={pending}
                data-testid="login-platform-admin"
                onClick={(event) => submit(event, PLATFORM_ADMIN_IDP)}
              >
                {t('login.platformAdmin')}
              </Button>
            </form>

            <p className="text-2xs leading-relaxed text-subtle-foreground">{t('login.sso')}</p>
          </div>
        </div>
      </main>

      <footer className="flex flex-wrap items-center justify-between gap-x-6 gap-y-2 border-t bg-background/70 px-6 py-4 text-2xs text-muted-foreground">
        <span>{t('login.hostedOn', { infra: env.hostingLabel, country: env.hostingCountry })}</span>
        <nav className="flex items-center gap-4">
          <a className="hover:text-foreground" href="/docs">
            {t('login.documentation')}
          </a>
          <a className="hover:text-foreground" href="/docs/confidentialite">
            {t('login.privacy')}
          </a>
          <a className="hover:text-foreground" href="/docs/securite">
            {t('login.security')}
          </a>
          <span className="font-mono">{t('login.version', { version: __APP_VERSION__ })}</span>
        </nav>
      </footer>
    </div>
  );
}
