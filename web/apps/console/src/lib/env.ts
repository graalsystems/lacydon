// SPDX-License-Identifier: Apache-2.0
import { z } from 'zod';

/**
 * Runtime configuration injected by /env.js (public/env.js in dev, envsubst template in the image).
 * A single image for all environments: nothing is frozen at build time.
 */
const RuntimeEnvSchema = z.object({
  /** The backend serves everything under /api/v1: `/api` alone answers 404 (measured 2026-09-25). */
  apiUrl: z.string().min(1).default('/api/v1'),
  oidcBaseUrl: z.string().default(''),
  /** Public clientId of the console in each realm — `graal-ui` (dev/keycloak/README.md §3). */
  oidcClientId: z.string().min(1).default('graal-ui'),
  mcpUrl: z.string().default(''),
  hostingLabel: z.string().default(''),
  hostingCountry: z.string().default('FR'),
  defaultTenant: z.string().default(''),
  /**
   * The billing model of the deployment (ADR 0089): the SAME value as graal-api's `GRAAL_BILLING_MODE` (the
   * chart derives both from `billing.mode`). `self-hosted` by default, like the application; only the
   * "Subscription" page depends on it (a mask: the backend answers 501 in `saas`).
   */
  /**
   * Deployment theme (`GRAAL_THEME_URL`): the URL, of the SAME origin (`/theme` in the image: the chart's
   * `console.theme.configMap` ConfigMap volume), of a folder built by `graal-theme folder`
   * (`theme.resolved.json`, a resolved theme of @graalsystems/theme, and `theme.css`). Empty = no deployment
   * theme, no request goes out (`features/branding/deployment-theme.ts`).
   */
  themeUrl: z.string().default(''),
  billingMode: z
    .string()
    .default('self-hosted')
    .transform((value): 'saas' | 'self-hosted' =>
      value.trim().toLowerCase() === 'saas' ? 'saas' : 'self-hosted',
    ),
  /**
   * MSW mocks: '1' connects the MSW service worker **and** the local authentication
   * provider — no network call goes out. Any other value = real API + real Keycloak
   * (`GRAAL_LIVE=1 pnpm dev` in development, `GRAAL_MOCKS=` empty in the image).
   */
  mocks: z
    .union([z.string(), z.boolean()])
    .default('')
    .transform((value) => value === true || value === '1' || value === 'true'),
  /**
   * Authentication provider, independent of the API mocks:
   * `oidc` = real Keycloak, `mock` = local session. Empty = derived from `mocks`.
   * The two are separate so that the real OIDC flow can be checked against a local Keycloak
   * while `graal-api` (hence the tenant → realm lookup) does not exist yet.
   */
  auth: z.enum(['oidc', 'mock']).or(z.literal('')).default(''),
});

export type RuntimeEnv = z.infer<typeof RuntimeEnvSchema>;

declare global {
  interface Window {
    __GRAAL_ENV__?: Partial<Record<keyof RuntimeEnv, string>>;
  }
}

let cached: RuntimeEnv | undefined;

export function runtimeEnv(): RuntimeEnv {
  if (!cached) {
    const parsed = RuntimeEnvSchema.safeParse(
      typeof window === 'undefined' ? {} : (window.__GRAAL_ENV__ ?? {}),
    );
    cached = parsed.success ? parsed.data : RuntimeEnvSchema.parse({});
  }
  return cached;
}

export function authMode(): 'oidc' | 'mock' {
  const env = runtimeEnv();
  return env.auth === '' ? (env.mocks ? 'mock' : 'oidc') : env.auth;
}

/** Tests only: replays the read of window.__GRAAL_ENV__. */
export function resetRuntimeEnv(): void {
  cached = undefined;
}
