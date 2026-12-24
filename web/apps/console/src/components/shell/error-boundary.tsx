// SPDX-License-Identifier: Apache-2.0
import { ApiError } from '@graal/api';
import { useRouter, type ErrorComponentProps } from '@tanstack/react-router';
import { TriangleAlertIcon } from 'lucide-react';
import { Component, useEffect, type ErrorInfo, type ReactNode } from 'react';
import { useTranslation } from 'react-i18next';
import { ProblemReference } from '@/components/patterns/problem-reference';
import { Button } from '@/components/ui/button';
import { reportClientError } from '@/lib/client-errors';

/**
 * What the user sees when a screen crashes (render or route loading): a translated
 * message, and — if the failure comes from the API and it set a reference (`traceId` of the
 * `Error` body, otherwise `X-Request-Id`) — "Référence : xxxxxxxx" to pass to support. No
 * external telemetry: nothing goes anywhere but to graal-api.
 *
 * No router hook here: the same view serves the root boundary (`AppErrorBoundary`), which
 * surrounds `RouterProvider` and can therefore be displayed outside any router context.
 */
export function ErrorFallback({ error, onRetry }: { error: unknown; onRetry?: () => void }) {
  const { t } = useTranslation();
  const reference = error instanceof ApiError ? error.traceId : undefined;
  return (
    <div
      className="flex min-h-[60vh] flex-col items-center justify-center gap-3 px-6 py-14 text-center"
      role="alert"
      data-testid="error-boundary"
    >
      <span className="inline-flex size-9 items-center justify-center rounded-xl bg-danger-subtle text-danger-text">
        <TriangleAlertIcon className="size-4.5" aria-hidden />
      </span>
      <div className="max-w-md space-y-1">
        <p className="text-body font-medium text-foreground">{t('errorBoundary.title')}</p>
        <p className="text-control text-muted-foreground">{t('errorBoundary.description')}</p>
        {reference && <ProblemReference traceId={reference} className="pt-1" />}
      </div>
      <div className="flex flex-wrap items-center justify-center gap-2">
        {onRetry && (
          <Button type="button" size="sm" onClick={onRetry}>
            {t('errorBoundary.retry')}
          </Button>
        )}
        <Button type="button" variant="outline" size="sm" onClick={() => window.location.reload()}>
          {t('errorBoundary.reload')}
        </Button>
        <Button variant="ghost" size="sm" asChild>
          <a href="/">{t('errorBoundary.home')}</a>
        </Button>
      </div>
    </div>
  );
}

/**
 * The router's `defaultErrorComponent`: any route whose render, `beforeLoad` or `loader`
 * throws an error displays it in place of the screen, the surrounding shell staying in place.
 * "Try again" reruns the route loading then resets the boundary.
 */
export function RouteErrorComponent({ error, reset }: ErrorComponentProps) {
  const router = useRouter();
  // Once per displayed error; the reporter deduplicates (StrictMode replays effects).
  useEffect(() => reportClientError('render', error), [error]);
  return (
    <ErrorFallback
      error={error}
      onRetry={() => {
        reset();
        void router.invalidate();
      }}
    />
  );
}

/**
 * Root boundary, AROUND `RouterProvider`: catches what escapes the route boundaries
 * (the router itself, the providers). Only way out: reload the page.
 */
export class AppErrorBoundary extends Component<
  { children: ReactNode; onError?: (error: unknown, info: ErrorInfo) => void },
  { error: unknown; failed: boolean }
> {
  override state = { error: undefined as unknown, failed: false };

  static getDerivedStateFromError(error: unknown) {
    return { error, failed: true };
  }

  override componentDidCatch(error: unknown, info: ErrorInfo) {
    reportClientError('render', error);
    this.props.onError?.(error, info);
  }

  override render() {
    return this.state.failed ? <ErrorFallback error={this.state.error} /> : this.props.children;
  }
}
