// SPDX-License-Identifier: Apache-2.0
import { Link } from '@tanstack/react-router';
import { Handle, Position, type Node, type NodeProps } from '@xyflow/react';
import { ArrowUpRightIcon, LockIcon, RepeatIcon, TriangleAlertIcon } from 'lucide-react';
import { useTranslation } from 'react-i18next';
import type { ContractTask } from '@/api/contract';
import { StatusBadge, type RunStatus } from '@/components/patterns';
import { EntityName } from '@/features/references/entity-ref';
import { cn } from '@/lib/utils';
import { StepIoRows } from './graph-io';
import { highlightOf, useGraphIo } from './io-highlight';
import type { StepIo } from './step-io';
import type { StepTarget } from './step-links';
import {
  isMarkerType,
  isStepType,
  MARKER_ICONS,
  STEP_ICONS,
  STEP_TONES,
  stepTypeLabel,
  UNKNOWN_STEP_ICON,
} from './step-types';
import { NODE_WIDTH } from './workflow-graph';

/**
 * Un nœud d'étape, partagé par l'éditeur (problèmes signalés) et la page d'un run (statut). La couleur
 * n'est jamais seule : le statut a sa pastille (icône + libellé), un problème son icône.
 */
export type StepNodeData = {
  task: ContractTask;
  problems?: number;
  status?: RunStatus;
  /** Résumé d'un éventail sur la page d'un run (« 3 éléments »). */
  detail?: string;
  /** Une approbation qui attend une décision. */
  waiting?: boolean;
  /** Lecture (résumé, run) : le job ou le workflow que l'étape lance, affiché par son NOM (règle 21). */
  reference?: { tenantId: string; projectId: string; target: StepTarget };
  /** Lecture : la page où mène l'étape (son job, son workflow, ou le run lancé) et le libellé du lien. */
  link?: { href: string; label: string };
  /** Les connexions que l'étape lit et écrit (pastilles, `step-io.ts`), quand elles sont connues. */
  io?: StepIo;
};
export type StepFlowNode = Node<StepNodeData, 'step'>;

const STATUS_FRAME: Record<RunStatus, string> = {
  succeeded: 'border-success/50 bg-success-subtle',
  failed: 'border-danger/50 bg-danger-subtle',
  running: 'border-info/50 bg-info-subtle',
  retrying: 'border-warning/50 bg-warning-subtle',
  skipped: 'border-border bg-surface-2 opacity-70',
  cancelled: 'border-border bg-surface-2',
  pending: 'border-dashed border-scheduled/50 bg-surface-1',
  queued: 'border-dashed border-border bg-surface-1',
};

export function StepNode({ data, selected }: NodeProps<StepFlowNode>) {
  const { t } = useTranslation();
  const { task } = data;
  const known = isStepType(task.type);
  const Icon = known
    ? STEP_ICONS[task.type as keyof typeof STEP_ICONS]
    : isMarkerType(task.type)
      ? MARKER_ICONS[task.type]
      : UNKNOWN_STEP_ICON;
  const typeLabel = stepTypeLabel(t, task.type);
  const highlight = highlightOf(data.io, useGraphIo()?.active ?? null);
  return (
    <div
      style={{ width: NODE_WIDTH }}
      className={cn(
        'rounded-xl border text-left shadow-sm transition-[opacity,box-shadow,border-color]',
        data.status ? STATUS_FRAME[data.status] : 'bg-surface-1',
        (data.problems ?? 0) > 0 && !data.status && 'border-danger/60',
        data.waiting && 'ring-2 ring-warning/60',
        selected && 'border-signal-text ring-1 ring-signal-text',
        highlight === 'on' && 'border-signal-text ring-2 ring-signal-text',
        highlight === 'dim' && 'opacity-35',
      )}
      data-testid={`step-node-${task.name ?? ''}`}
      data-status={data.status}
      data-highlight={highlight}
    >
      <Handle type="target" position={Position.Left} />
      {/* Hauteur FIXE (`STEP_HEADER_HEIGHT` de `graph-layout.ts`) : une ligne de nom, une ligne de cible. */}
      <div className="flex h-13 items-center gap-2 px-3">
        <span
          className={cn(
            'inline-flex size-6 shrink-0 items-center justify-center rounded-md',
            known ? STEP_TONES[task.type as keyof typeof STEP_TONES] : 'bg-surface-2 text-muted-foreground',
          )}
        >
          <Icon className="size-3.5" aria-hidden />
        </span>
        <div className="min-w-0 flex-1">
          {/* 14 px (lisible au zoom d'ajustement, 2026-11-08) sur une ligne ; le nom entier en infobulle. */}
          <div
            className="truncate text-sm leading-5 font-medium text-foreground"
            title={task.name || undefined}
            data-testid="step-name"
          >
            {task.name || '—'}
          </div>
          <div className="truncate text-xs leading-4 text-muted-foreground" data-testid="step-target">
            {typeLabel}
            {data.reference && (
              <>
                {' · '}
                <span className="text-foreground">
                  <EntityName
                    tenantId={data.reference.tenantId}
                    kind={data.reference.target.kind}
                    id={data.reference.target.id}
                    scope={{ projectId: data.reference.projectId }}
                    prefer="list"
                  />
                </span>
              </>
            )}
          </div>
        </div>
        {data.link && (
          // Un vrai lien (clavier, clic du milieu) ; `nodrag nopan` : le presser ne déplace pas le graphe.
          <Link
            to={data.link.href}
            draggable={false}
            onClick={(event) => event.stopPropagation()}
            className="nodrag nopan inline-flex size-6 shrink-0 items-center justify-center rounded-md text-muted-foreground hover:bg-surface-2 hover:text-signal-text focus-visible:ring-2 focus-visible:ring-ring focus-visible:outline-none"
            aria-label={data.link.label}
            title={data.link.label}
            data-testid={`step-link-${task.name ?? ''}`}
          >
            <ArrowUpRightIcon className="size-3.5" aria-hidden />
          </Link>
        )}
        {(data.problems ?? 0) > 0 && (
          <span
            className="inline-flex items-center gap-0.5 text-2xs text-danger-text"
            title={t('workflowEditor.canvas.problems', { count: data.problems })}
          >
            <TriangleAlertIcon className="size-3" aria-hidden />
            {data.problems}
          </span>
        )}
      </div>
      {data.io && <StepIoRows io={data.io} />}
      {(data.status || task.for_each || task.lock || data.detail) && (
        <div className="flex flex-wrap items-center gap-1.5 border-t px-3 py-1.5">
          {data.status && <StatusBadge status={data.status} />}
          {task.for_each && (
            <span className="inline-flex items-center gap-1 text-2xs text-muted-foreground">
              <RepeatIcon className="size-3" aria-hidden />
              {data.detail ?? t('workflowEditor.canvas.forEach')}
            </span>
          )}
          {task.lock && (
            <span className="inline-flex items-center gap-1 font-mono text-2xs text-muted-foreground">
              <LockIcon className="size-3" aria-hidden />
              {t('workflowEditor.canvas.lock', { lock: task.lock })}
            </span>
          )}
        </div>
      )}
      <Handle type="source" position={Position.Right} />
    </div>
  );
}
