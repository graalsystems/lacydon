// SPDX-License-Identifier: Apache-2.0
import { useQuery } from '@tanstack/react-query';
import { useMemo, useState } from 'react';
import { useTranslation } from 'react-i18next';
import { toast } from 'sonner';
import { FormFields, type FieldSpec, type FormApi } from '@/components/patterns';
import { connectionsQuery } from '@/features/data/connections/connection-api';
import {
  acceptsConnection,
  CONNECTION_TARGETS,
  connectionTypeLabel,
  prefillFromConnection,
  referencesConnection,
} from './connection-prefill';
import type { GraalNode } from './graph-flow';
import type { NodeParams } from './node-types';

/**
 * Choice of a project connection to prefill a connector box (lot L07).
 *
 * The editor lives at the tenant level (no project in the URL): the project is the one the editor
 * already remembers for "Create a job" (`recallProject`, otherwise the tenant's first), and it is NAMED
 * in the field help. Without a known project, nothing is displayed. The choice is not stored in the
 * graph: it copies the connection's fields into the node (`prefillFromConnection`), the DAG never
 * references a connection.
 *
 * The field is a `select` of the patterns (`FormFields`), on a local `FormApi`: nothing hand-typed
 * here, and the list only offers the connections of the TYPE accepted by the box.
 */
/**
 * Name of the selector field, hence of its id (`field-projectConnection`). Not `connection`: a managed store box
 * (ADR 0120) has its OWN `connection` parameter, rendered just below, and two `id="field-connection"` in the panel
 * attached the "Store connection" label to the selector.
 */
const PICKER_FIELD = 'projectConnection';

export function ConnectionPicker({
  tenantId,
  projectId,
  projectName,
  node,
  onChange,
}: {
  tenantId: string;
  projectId: string | undefined;
  projectName: string | undefined;
  node: GraalNode;
  onChange: (nodeId: string, params: NodeParams) => void;
}) {
  if (!projectId || !CONNECTION_TARGETS[node.data.nodeType]) return null;
  return (
    <ProjectConnections
      tenantId={tenantId}
      projectId={projectId}
      projectName={projectName}
      node={node}
      onChange={onChange}
    />
  );
}

function ProjectConnections({
  tenantId,
  projectId,
  projectName,
  node,
  onChange,
}: {
  tenantId: string;
  projectId: string;
  projectName: string | undefined;
  node: GraalNode;
  onChange: (nodeId: string, params: NodeParams) => void;
}) {
  const { t } = useTranslation();
  const connections = useQuery(connectionsQuery(tenantId, projectId));
  const candidates = useMemo(
    () =>
      (connections.data ?? []).filter(
        (connection) => connection.id && acceptsConnection(node.data.nodeType, connection),
      ),
    [connections.data, node.data.nodeType],
  );
  // The choice is an action, not a node parameter: it lives here, for as long as the node is selected.
  const [chosen, setChosen] = useState('');

  const form = useMemo<FormApi>(
    () => ({
      values: { [PICKER_FIELD]: chosen },
      errors: {},
      errorFor: () => undefined,
      setValue: (_name, value) => {
        const connection = candidates.find((item) => item.id === value);
        if (!connection) return;
        setChosen(String(value));
        onChange(node.id, prefillFromConnection(node.data.nodeType, connection, node.data.params));
        toast.success(t('editor.connection.applied', { name: connection.name ?? connection.id ?? '' }));
      },
      blur: () => {},
      submit: () => ({ ok: true, values: { [PICKER_FIELD]: chosen } }),
      setFieldErrors: () => {},
      reset: () => {},
      isDirty: false,
    }),
    [chosen, candidates, node, onChange, t],
  );

  if (connections.isPending)
    return (
      <p className="px-1 text-control text-muted-foreground" data-testid="editor-connection-loading">
        {t('editor.connection.loading')}
      </p>
    );
  if (connections.error)
    return (
      <p className="px-1 text-control text-muted-foreground" data-testid="editor-connection-unavailable">
        {projectName
          ? t('editor.connection.unavailable', { project: projectName })
          : t('editor.connection.unavailable', { context: 'unnamed' })}
      </p>
    );
  if (candidates.length === 0)
    return (
      <p className="px-1 text-control text-muted-foreground" data-testid="editor-connection-none">
        {projectName
          ? t('editor.connection.none', { project: projectName })
          : t('editor.connection.none', { context: 'unnamed' })}
      </p>
    );

  const helpKey = referencesConnection(node.data.nodeType)
    ? 'editor.connection.helpReference'
    : 'editor.connection.help';
  const fields: FieldSpec[] = [
    {
      name: PICKER_FIELD,
      kind: 'select',
      label: t('editor.connection.label'),
      description: projectName ? t(helpKey, { project: projectName }) : t(helpKey, { context: 'unnamed' }),
      placeholder: t('editor.connection.placeholder'),
      options: candidates.map((connection) => ({
        value: connection.id!,
        label: `${connection.name ?? connection.id!} (${t(`editor.connection.types.${connectionTypeLabel(connection.type)}`)})`,
      })),
      wide: true,
    },
  ];
  return (
    <div className="rounded-lg border bg-surface-2 p-2" data-testid="editor-connection">
      <FormFields fields={fields} form={form} />
    </div>
  );
}
