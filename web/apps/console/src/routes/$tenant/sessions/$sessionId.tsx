// SPDX-License-Identifier: Apache-2.0
import { createFileRoute } from '@tanstack/react-router';
import { useTranslation } from 'react-i18next';
import { SessionDetailPage } from '@/features/sessions/session-pages';
import { ConsoleShell } from '@/features/shell/console-shell';
import { EntityName } from '@/features/references/entity-ref';
import { searchText } from '@/lib/valid-search';

/**
 * An interactive session: its state and its cells (ADR 0042 §5). `?code=` prefills the cell
 * ("Open in a notebook" of a catalog table); nothing is executed without a click.
 */
export const Route = createFileRoute('/$tenant/sessions/$sessionId')({
  validateSearch: (search: Record<string, unknown>): { code?: string } => {
    const code = searchText(search['code']).slice(0, 10_000);
    return code.trim() ? { code } : {};
  },
  component: SessionRoute,
});

function SessionRoute() {
  const { tenant, sessionId } = Route.useParams();
  const { code } = Route.useSearch();
  const { t } = useTranslation();
  return (
    <ConsoleShell
      tenantId={tenant}
      activeItem="sessions"
      crumbs={[
        { label: t('sessions.title') },
        { label: <EntityName tenantId={tenant} kind="session" id={sessionId} /> },
      ]}
    >
      <SessionDetailPage tenantId={tenant} sessionId={sessionId} {...(code ? { initialCode: code } : {})} />
    </ConsoleShell>
  );
}
