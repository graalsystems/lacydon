// SPDX-License-Identifier: Apache-2.0
import { rmSync } from 'node:fs';
import { createRequire } from 'node:module';
import { fileURLToPath, URL } from 'node:url';
import tailwindcss from '@tailwindcss/vite';
import { tanstackRouter } from '@tanstack/router-plugin/vite';
import react from '@vitejs/plugin-react';
import { defineConfig, type Plugin } from 'vite';

const { version } = createRequire(import.meta.url)('./package.json') as { version: string };

/**
 * Le service worker MSW vit dans public/ pour être servi tel quel en développement, mais il n'a
 * rien à faire dans une image de production : on le retire du dist sauf si GRAAL_MOCKS=1 est
 * explicitement posé au build (démo hors ligne).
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
 * Cible de la vraie API en développement. `/api` est proxifié par Vite vers graal-api : le
 * navigateur reste en MÊME origine (`localhost:5173`), exactement comme en production derrière
 * le VirtualServer (ADR 0006) — aucun élargissement CORS côté backend. Le websocket de
 * notifications (`/push`, monté hors `/api/v1` par le backend) est proxifié de la même façon.
 */
const API_TARGET = process.env.GRAAL_API_URL ?? 'http://localhost:8080';
const KC_URL = process.env.GRAAL_KC_URL ?? 'http://localhost:8089';

/**
 * `GRAAL_LIVE=1 pnpm dev` : la console parle à la VRAIE API et au vrai Keycloak, sans éditer
 * `public/env.js` (qui reste le mode mock, celui des smokes). Le fichier servi est celui que
 * l'image produirait avec `GRAAL_MOCKS=` vide : aucun secret, uniquement des URLs publiques.
 * Le tenant par défaut est `graal-admin` (realm `admin` de dev/keycloak) tant que le chantier 11
 * n'a pas livré `energie-demo`.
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
      hostingLabel: 'Poste de développement',
      hostingCountry: 'FR',
      defaultTenant: process.env.GRAAL_DEFAULT_TENANT ?? 'graal-admin',
      themeUrl: process.env.GRAAL_THEME_URL ?? '',
      // ADR 0089 : le modèle de facturation de la pile visée (graal-api local : self-hosted par défaut).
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
  // /design-lab est réservé au dev : exclu du build de prod sauf GRAAL_DESIGN_LAB=1.
  const withDesignLab = command === 'serve' || process.env.GRAAL_DESIGN_LAB === '1';
  return {
    plugins: [
      // Options partagées avec `tsr generate` dans tsr.config.json.
      tanstackRouter({
        target: 'react',
        autoCodeSplitting: true,
        ...(withDesignLab ? {} : { routeFileIgnorePattern: 'design-lab' }),
      }),
      react(),
      tailwindcss(),
      dropMockWorker(),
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
        // En mode mock, le service worker MSW intercepte avant le réseau : ce proxy ne sert alors à rien.
        '/api': { target: API_TARGET, changeOrigin: false },
        '/push': { target: API_TARGET, ws: true, changeOrigin: false },
      },
    },
    preview: { port: 5173, strictPort: true },
    build: { target: 'es2023', sourcemap: true },
  };
});
