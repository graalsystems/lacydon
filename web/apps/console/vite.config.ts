// SPDX-License-Identifier: Apache-2.0
import { rmSync } from 'node:fs';
import { createRequire } from 'node:module';
import { fileURLToPath, URL } from 'node:url';
import tailwindcss from '@tailwindcss/vite';
import { tanstackRouter } from '@tanstack/router-plugin/vite';
import react from '@vitejs/plugin-react';
import { defineConfig, type Plugin } from 'vite';
import { serveDocumentation } from './documentation.ts';

const { version } = createRequire(import.meta.url)('./package.json') as { version: string };

/**
 * The MSW service worker lives in public/ so as to be served as is in development, but it has
 * no business in a production image: we remove it from dist unless GRAAL_MOCKS=1 is
 * explicitly set at build time (offline demo).
 */
const dropMockWorker = (): Plugin => ({
  name: 'graal-drop-mock-worker',
  apply: 'build',
  closeBundle() {
    if (process.env.GRAAL_MOCKS === '1') return;
    rmSync(fileURLToPath(new URL('./dist/mockServiceWorker.js', import.meta.url)), { force: true });
  },
});

/**
 * Target of the real API in development. `/api` is proxied by Vite to graal-api: the
 * browser stays on the SAME origin (`localhost:5173`), exactly as in production behind
 * the VirtualServer (ADR 0006) — no CORS widening on the backend side. The notifications
 * websocket (`/push`, mounted outside `/api/v1` by the backend) is proxied the same way.
 */
const API_TARGET = process.env.GRAAL_API_URL ?? 'http://localhost:8080';
const KC_URL = process.env.GRAAL_KC_URL ?? 'http://localhost:8089';

/**
 * `GRAAL_LIVE=1 pnpm dev`: the console talks to the REAL API and the real Keycloak, without editing
 * `public/env.js` (which remains the mock mode, that of the smoke tests). The file served is the one
 * the image would produce with `GRAAL_MOCKS=` empty: no secret, only public URLs.
 * The default tenant is `graal-admin` (realm `admin` of dev/keycloak) as long as workstream 11
 * has not delivered `energie-demo`.
 */
const liveEnv = (): Plugin => ({
  name: 'graal-live-env',
  apply: 'serve',
  configureServer(server) {
    if (process.env.GRAAL_LIVE !== '1') return;
    const env = {
      apiUrl: '/api/v1',
      oidcBaseUrl: KC_URL,
      oidcClientId: 'graal-ui',
      mcpUrl: process.env.GRAAL_MCP_URL ?? '',
      hostingLabel: 'Development workstation',
      hostingCountry: 'FR',
      defaultTenant: process.env.GRAAL_DEFAULT_TENANT ?? 'graal-admin',
      themeUrl: process.env.GRAAL_THEME_URL ?? '',
      // ADR 0089: the billing model of the target stack (local graal-api: self-hosted by default).
      billingMode: process.env.GRAAL_BILLING_MODE ?? 'self-hosted',
      mocks: '',
      auth: 'oidc',
    };
    server.middlewares.use((req, res, next) => {
      if ((req.url ?? '').split('?')[0] !== '/env.js') return next();
      res.setHeader('Content-Type', 'application/javascript');
      res.setHeader('Cache-Control', 'no-store');
      res.end(`window.__GRAAL_ENV__ = ${JSON.stringify(env)};`);
    });
  },
});

export default defineConfig(({ command }) => {
  // /design-lab is reserved for dev: excluded from the prod build unless GRAAL_DESIGN_LAB=1.
  const withDesignLab = command === 'serve' || process.env.GRAAL_DESIGN_LAB === '1';
  return {
    plugins: [
      // Options shared with `tsr generate` in tsr.config.json.
      tanstackRouter({
        target: 'react',
        autoCodeSplitting: true,
        ...(withDesignLab ? {} : { routeFileIgnorePattern: 'design-lab' }),
      }),
      react(),
      tailwindcss(),
      dropMockWorker(),
      serveDocumentation(),
      liveEnv(),
    ],
    define: { __APP_VERSION__: JSON.stringify(version) },
    resolve: {
      alias: { '@': fileURLToPath(new URL('./src', import.meta.url)) },
    },
    server: {
      port: 5173,
      strictPort: true,
      proxy: {
        // In mock mode, the MSW service worker intercepts before the network: this proxy is then useless.
        '/api': { target: API_TARGET, changeOrigin: false },
        '/push': { target: API_TARGET, ws: true, changeOrigin: false },
      },
    },
    preview: { port: 5173, strictPort: true },
    build: { target: 'es2023', sourcemap: true },
  };
});
