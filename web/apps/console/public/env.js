// SPDX-License-Identifier: Apache-2.0
// Configuration d'exécution — valeurs de DEV. En image, ce fichier est remplacé par
// docker/templates/env.js.template (envsubst nginx, variables GRAAL_*). Aucun secret ici.
window.__GRAAL_ENV__ = {
  // Le backend sert TOUT sous /api/v1 (`Constants.V1` des routeurs WebFlux) : `/api/projects`
  // répond 404. Mesuré le 2026-09-25 contre graal-api (main 9578bd0). En dev, /api est
  // proxifié par Vite vers http://localhost:8080 (vite.config.ts) : même origine, pas de CORS.
  apiUrl: '/api/v1',
  oidcBaseUrl: 'http://localhost:8089',
  oidcClientId: 'graal-ui',
  mcpUrl: 'http://localhost:8787/mcp',
  hostingLabel: 'Kubernetes on-premise',
  hostingCountry: 'FR',
  defaultTenant: 'energie-demo',
  // Dossier du thème de déploiement (theme.resolved.json + theme.css, la sortie de `graal-theme folder`, même origine) ; vide = pas de thème, aucune requête.
  themeUrl: '',
  // Le modèle de facturation (ADR 0089) : `self-hosted` (page « Abonnement ») ou `saas`. En image : GRAAL_BILLING_MODE.
  billingMode: 'self-hosted',
  // Par défaut la console tourne sur les mocks MSW (src/mocks/) et le fournisseur
  // d'authentification local. Pour la VRAIE API + le vrai Keycloak, ne pas éditer ce fichier :
  // `GRAAL_LIVE=1 pnpm -C web/apps/console dev` sert un env.js « live » (voir vite.config.ts et
  // web/apps/console/CLAUDE.md).
  mocks: '1',
  // '' = déduit de `mocks`. 'oidc' force le vrai Keycloak tout en gardant les mocks d'API
  // (c'est ainsi que le flow OIDC a d'abord été vérifié : e2e/oidc.spec.ts).
  auth: '',
};
