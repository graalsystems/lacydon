// SPDX-License-Identifier: Apache-2.0
import { rmSync } from 'node:fs';
import { createRequire } from 'node:module';
import { resolve } from 'node:path';
import tailwindcss from '@tailwindcss/vite';
import { tanstackRouter } from '@tanstack/router-plugin/vite';
import react from '@vitejs/plugin-react';
import { defineConfig, searchForWorkspaceRoot, type Plugin } from 'vite';
import { serveDocumentation } from './documentation.ts';
import { consoleModules } from './modules.config.ts';

const { version } = createRequire(import.meta.url)('./package.json') as { version: string };

/**
 * The MSW service worker lives in public/ so as to be served as is in development, but it has
 * no business in a production image: we remove it from the build, wherever it is written, unless
 * GRAAL_MOCKS=1 is explicitly set at build time (offline demo).
 */
const dropMockWorker = (): Plugin => {
  let output = '';
  return {
    name: 'graal-drop-mock-worker',
    apply: 'build',
    configResolved(config) {
      output = resolve(config.root, config.build.outDir);
    },
    closeBundle() {
      if (process.env.GRAAL_MOCKS === '1') return;
      rmSync(resolve(output, 'mockServiceWorker.js'), { force: true });
    },
  };
};

/**
 * The stylesheet of a console built with a module also takes the classes of that module, which may
 * live elsewhere. Without one, the end-to-end fixtures (a sample module among them) are left out. In
 * CSS alone the two cannot be written: an excluded folder cannot be taken back.
 */
const moduleStyles = (directory: string | undefined): Plugin => ({
  name: 'graal-module-styles',
  enforce: 'pre',
  transform(code, id) {
    if (!id.split('?')[0]?.endsWith('/src/styles/app.css')) return null;
    const source = directory ? JSON.stringify(directory) : 'not "../../e2e"';
    return { code: `${code}\n@source ${source};\n`, map: null };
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
  const modules = consoleModules();
  return {
    plugins: [
      // Before tailwindcss(): it must see the added line.
      moduleStyles(modules.directory),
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
    resolve: { alias: modules.alias, dedupe: modules.dedupe },
    server: {
      // The dev server refuses files outside the workspace unless told.
      ...(modules.directory
        ? { fs: { allow: [searchForWorkspaceRoot(process.cwd()), modules.directory] } }
        : {}),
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
