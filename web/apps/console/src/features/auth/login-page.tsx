// SPDX-License-Identifier: Apache-2.0
import { ApiError } from '@graal/api';
import { useState, type FormEvent } from 'react';
import { useTranslation } from 'react-i18next';
import { beginSignIn } from '@/auth/auth-service';
import { cachedDomain, lookupRealm } from '@/auth/realm';
import { lastTenant } from '@/auth/session';
import { hostedOn } from '@/components/brand/hosted-on';
import { Wordmark } from '@/components/brand/logo';
import { Button } from '@/components/ui/button';
import { Input } from '@/components/ui/input';
import { Label } from '@/components/ui/label';
import { Spinner } from '@/components/ui/spinner';
import { hostBrand } from '@/features/branding/host-brand';
import { useDeploymentBrand } from '@/features/branding/use-deployment-brand';
import { runtimeEnv } from '@/lib/env';

/** Alias of the IdP that federates the `admin` realm in each tenant realm (SharedConstants.ADMIN_IDP_ALIAS). */
const PLATFORM_ADMIN_IDP = 'admin';
const TENANT_PATTERN = /^[a-z0-9]([a-z0-9-]{0,60}[a-z0-9])?$/;

type LoginError = 'required' | 'invalid' | 'unknownTenant' | 'unreachable';

/**
 * Sign-in page. The tenant typed is resolved into a Keycloak realm by the **public lookup**
 * (`GET /tenants/{id}?attribute=realm`), then oidc-client-ts takes over: one `UserManager`
 * per realm, code flow + PKCE S256 on the public client `graal-ui`.
 * "Electric night" pass (2026-10-02): grainy aurora background (the site's, toned down),
 * tagline and title in Geist 300, square-cornered card with offset shadow; page footer
 * "Hosted on: <infra> · <country>" (values from env.js; nothing when the operator declared none).
 *
 * The organization is prefilled, in this order: that of the URL (`?tenant=`, set by a route's
 * guard), that of the custom domain serving the page (read before rendering by `prefetchHostBrand`), the
 * last one kept by this browser (`lastTenant`, in localStorage), otherwise that of env.js.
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
  // Brand of the custom domain (read before rendering): logo and name instead of the graal mark.
  // Without a domain brand: that of the deployment theme (`GRAAL_THEME_URL`), otherwise the graal logo.
  const host = hostBrand();
  const deployed = useDeploymentBrand();
  const brand = host?.logoUrl || host?.brandName ? host : (deployed ?? host);
  const [logoFailed, setLogoFailed] = useState(false);
  // The deployment theme's logo is only a symbol (`deploymentBrand` then returns logo AND name): the product
  // name is written next to it. The logo of a custom domain stays alone, as before.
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
        // Another organization than the one of the link: its guard would ask to sign in again, and
        // again. The sign-in goes to the start of the organization that was chosen.
        const changed = defaultTenant !== undefined && defaultTenant.toLowerCase() !== value;
        await beginSignIn({
          tenantId: value,
          realm,
          returnTo: changed ? '/' : returnTo,
          ...(idpHint ? { idpHint } : {}),
        });
        // beginSignIn leaves the page (redirect to the identity provider): we stay
        // in the "redirecting" state until the browser changes document.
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
              // Like the Agentic Platform sign-in page: the symbol, then the product name.
              <span className="flex items-center gap-2.5" data-testid="login-brand">
                {/* Decorative: the name written next to it already says it. */}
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
              <Wordmark withTagline className="h-10 text-foreground" />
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
              {/* Secondary link, not a second button: the label is long, it must be able to wrap
                  in the card (the button's `whitespace-nowrap` made it overflow, 2026-11-03). */}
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
        <span>{hostedOn(t, env.hostingLabel, env.hostingCountry)}</span>
        <nav className="flex items-center gap-4">
          <a className="hover:text-foreground" href="/docs">
            {t('login.documentation')}
          </a>
          <a className="hover:text-foreground" href="/docs/confidentialite">
            {t('login.privacy')}
          </a>
          <a className="hover:text-foreground" href="/docs/security">
            {t('login.security')}
          </a>
          <span className="font-mono">{t('login.version', { version: __APP_VERSION__ })}</span>
        </nav>
      </footer>
    </div>
  );
}
