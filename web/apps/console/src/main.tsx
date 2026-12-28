// SPDX-License-Identifier: Apache-2.0
import { setApiBaseUrl } from '@graal/api';
import { createQueryClient } from '@/lib/query-client';
import '@graalsystems/fonts/fonts.css';
import './styles/app.css';
import './i18n';
// Checks the add-on modules of this build and registers their texts (none in an ordinary build).
import './modules/registry';
import { QueryClientProvider } from '@tanstack/react-query';
import { createRouter, RouterProvider } from '@tanstack/react-router';
import { MotionConfig } from 'motion/react';
import { StrictMode } from 'react';
import { createRoot } from 'react-dom/client';
import { AppErrorBoundary, RouteErrorComponent } from '@/components/shell/error-boundary';
import { Toaster } from '@/components/ui/sonner';
import { TooltipProvider } from '@/components/ui/tooltip';
import { prefetchDeploymentTheme } from '@/features/branding/deployment-theme';
import { prefetchHostBrand } from '@/features/branding/host-brand';
import { ConsoleLabelsProvider } from '@/i18n/labels-provider';
import { runtimeEnv } from '@/lib/env';
import { readSearch } from '@/lib/read-search';
import { readOnlyValidSearch } from '@/lib/valid-search';
import { applyStoredTheme, ThemeProvider } from '@/theme/theme-provider';
import { routeTree } from './routeTree.gen';

// Before the first render: <html data-theme data-mode> is set here and nowhere else.
// index.html freezes no theme — changing DEFAULT_THEME (src/theme/themes.ts) is enough.
// With a deployment theme (GRAAL_THEME_URL), it is set once that one is read (see `start`).
if (!runtimeEnv().themeUrl) applyStoredTheme();

setApiBaseUrl(runtimeEnv().apiUrl);

const queryClient = createQueryClient();

// Any route that throws (render, beforeLoad, loader) shows `RouteErrorComponent`: translated message
// and API correlation reference when there is one. `AppErrorBoundary` catches the rest.
readOnlyValidSearch(routeTree);
const router = createRouter({
  routeTree,
  parseSearch: readSearch,
  defaultPreload: 'intent',
  scrollRestoration: true,
  defaultErrorComponent: RouteErrorComponent,
});

declare module '@tanstack/react-router' {
  interface Register {
    router: typeof router;
  }
}

const container = document.getElementById('root');
if (!container) throw new Error('#root not found in index.html');

function render() {
  createRoot(container!).render(
    <StrictMode>
      <ThemeProvider>
        <ConsoleLabelsProvider>
          {/* reducedMotion="user": the 120–180 ms animations are turned off if the OS asks for it. */}
          <MotionConfig reducedMotion="user">
            <QueryClientProvider client={queryClient}>
              <TooltipProvider delayDuration={200}>
                <AppErrorBoundary>
                  <RouterProvider router={router} />
                </AppErrorBoundary>
                <Toaster position="bottom-right" />
              </TooltipProvider>
            </QueryClientProvider>
          </MotionConfig>
        </ConsoleLabelsProvider>
      </ThemeProvider>
    </StrictMode>,
  );
}

// The deployment theme (GRAAL_THEME_URL), then the brand of a custom domain, are read (and
// applied) just before, each bounded to 2.5 s; the tenant color goes on top.
const start = async () => {
  await prefetchDeploymentTheme();
  if (runtimeEnv().themeUrl) applyStoredTheme();
  await prefetchHostBrand().catch(() => undefined);
  render();
};
// The MSW mocks must be ready BEFORE the first render: otherwise the first router request
// (tenant → realm lookup) goes out to the network and fails. Dynamic import: none of
// this enters the main bundle when GRAAL_MOCKS is not set.
if (runtimeEnv().mocks) {
  void import('./mocks/start').then(({ startMocks }) => startMocks()).then(start, start);
} else {
  void start();
}
