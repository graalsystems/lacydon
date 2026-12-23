// SPDX-License-Identifier: Apache-2.0
import type { ResolvedTheme } from '@graalsystems/theme';
import acmeRaw from '@graalsystems/themes/example/folder/theme.resolved.json?raw';
import { render, screen } from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { clearDomainCache, clearRealmCache } from '@/auth/realm';
import { rememberTenant } from '@/auth/session';
import { prefetchDeploymentTheme, resetDeploymentTheme } from '@/features/branding/deployment-theme';
import { prefetchHostBrand } from '@/features/branding/host-brand';
import { resetRuntimeEnv } from '@/lib/env';
import { LoginPage } from './login-page';

const json = (body: unknown) =>
  new Response(JSON.stringify(body), { status: 200, headers: { 'Content-Type': 'application/json' } });

function reset() {
  clearDomainCache();
  clearRealmCache();
  resetDeploymentTheme();
  localStorage.clear();
  sessionStorage.clear();
  // No default organization in env.js: what is prefilled comes from the page.
  window.__GRAAL_ENV__ = { apiUrl: '/api', themeUrl: '/theme' };
  resetRuntimeEnv();
}

/** jsdom does not load stylesheets: the theme sheet "loads" as soon as it is added. */
function stylesheetsLoad() {
  const observer = new MutationObserver((records) => {
    for (const record of records)
      for (const node of Array.from(record.addedNodes))
        if (node instanceof HTMLLinkElement && node.rel === 'stylesheet')
          queueMicrotask(() => node.dispatchEvent(new Event('load')));
  });
  observer.observe(document.head, { childList: true });
  return () => observer.disconnect();
}

// The field by its id: tests do not load translations (the label there is the key).
const tenantField = () => document.getElementById('tenant') as HTMLInputElement;

describe('login page: prefilled organization', () => {
  beforeEach(reset);
  afterEach(() => vi.restoreAllMocks());

  it('takes up the organization remembered by this browser, even in a new tab', () => {
    rememberTenant('energie-demo', 'energie-demo');
    sessionStorage.clear(); // a new tab: only the browser's memory (localStorage) remains
    render(<LoginPage />);
    expect(tenantField().value).toBe('energie-demo');
  });

  it('the organization in the URL (`?tenant=`) comes before the remembered one', () => {
    rememberTenant('energie-demo', 'energie-demo');
    render(<LoginPage defaultTenant="other" />);
    expect(tenantField().value).toBe('other');
  });

  it('on a tenant’s custom domain, it is their organization', async () => {
    rememberTenant('energie-demo', 'energie-demo');
    vi.spyOn(globalThis, 'fetch').mockResolvedValue(
      json({ id: 'client-a', realm: 'client-a', domain: 'data.client-a.com' }),
    );
    const location = vi.spyOn(window, 'location', 'get').mockReturnValue({
      ...window.location,
      hostname: 'data.client-a.com',
    } as Location);
    await prefetchHostBrand();
    render(<LoginPage />);
    expect(tenantField().value).toBe('client-a');
    location.mockRestore();
  });

  it('nothing remembered, no domain, no default: the field is empty', () => {
    render(<LoginPage />);
    expect(tenantField().value).toBe('');
  });
});

describe('login page: deployment theme branding', () => {
  let stop = () => undefined as void;
  beforeEach(reset);
  afterEach(() => {
    stop();
    vi.restoreAllMocks();
  });

  const acme = (): ResolvedTheme => JSON.parse(acmeRaw) as ResolvedTheme;

  it('a symbol logo: the product name is written next to it, the logo becomes decorative', async () => {
    stop = stylesheetsLoad();
    vi.spyOn(globalThis, 'fetch').mockImplementation(() => Promise.resolve(json(acme())));
    await prefetchDeploymentTheme('/theme', 2500, () => Promise.resolve('symbol'));
    render(<LoginPage />);
    expect(screen.getByTestId('login-brand-name').textContent).toBe('Acme Data');
    expect(screen.getByTestId('login-brand-logo').getAttribute('alt')).toBe('');
  });

  it('a logotype: the logo alone, without a name next to it (as before)', async () => {
    stop = stylesheetsLoad();
    vi.spyOn(globalThis, 'fetch').mockImplementation(() => Promise.resolve(json(acme())));
    await prefetchDeploymentTheme('/theme', 2500, () => Promise.resolve('logotype'));
    render(<LoginPage />);
    expect(screen.queryByTestId('login-brand-name')).toBeNull();
    expect(screen.getByTestId('login-brand-logo')).toBeTruthy();
  });
});
