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
 * Choix d'une connexion du projet pour pré-remplir une boîte de connecteur (lot L07).
 *
 * L'éditeur vit au niveau du locataire (pas de projet dans l'URL) : le projet est celui que l'éditeur
 * retient déjà pour « Créer un job » (`recallProject`, sinon le premier du locataire), et il est NOMMÉ
 * dans l'aide du champ. Sans projet connu, rien n'est affiché. Le choix n'est pas rangé dans le
 * graphe : il recopie les champs de la connexion dans le nœud (`prefillFromConnection`), le DAG ne
 * référence jamais une connexion.
 *
 * Le champ est un `select` des patterns (`FormFields`), sur un `FormApi` local : aucune saisie à la
 * main ici, et la liste ne propose que les connexions du TYPE accepté par la boîte.
 */
/**
 * Nom du champ du sélecteur, donc de son id (`field-projectConnection`). Pas `connection` : une boîte de magasin géré
 * (ADR 0120) a son PROPRE paramètre `connection`, rendu juste dessous, et deux `id="field-connection"` dans le panneau
 * rattachaient le libellé « Connexion du magasin » au sélecteur.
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
  // Le choix est un geste, pas un paramètre du nœud : il vit ici, le temps de la sélection du nœud.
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
