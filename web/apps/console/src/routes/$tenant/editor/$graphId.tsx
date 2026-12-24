// SPDX-License-Identifier: Apache-2.0
import { createFileRoute } from '@tanstack/react-router';
import { useTranslation } from 'react-i18next';
import { EditorPage } from '@/features/editor/editor-page';
import { ConsoleShell } from '@/features/shell/console-shell';
import { EntityName } from '@/features/references/entity-ref';

/**
 * Low-code editor, act 3: `docs/porting/wave-1/low-code-editor.md`.
 * Route `/draw/:resourceType/:drawMode/:graphId` in legacy — the three segments were used to
 * route the iframe's messages. Without an iframe, only the graph id remains useful.
 */
export const Route = createFileRoute('/$tenant/editor/$graphId')({ component: EditorRoute });

function EditorRoute() {
  const { tenant, graphId } = Route.useParams();
  const { t } = useTranslation();
  return (
    <ConsoleShell
      tenantId={tenant}
      activeItem="editor"
      crumbs={[
        { label: t('nav.items.editor') },
        { label: <EntityName tenantId={tenant} kind="graph" id={graphId} /> },
      ]}
    >
      <EditorPage tenantId={tenant} graphId={graphId} />
    </ConsoleShell>
  );
}
