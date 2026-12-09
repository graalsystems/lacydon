// SPDX-License-Identifier: Apache-2.0
/**
 * Patterns de la console — **gelés le J3**. Contrat d'usage : `CLAUDE.md` de ce dossier.
 * Un écran de portage importe depuis ici, et seulement depuis ici.
 */
export { AgentBadge } from './agent-badge';
export { Can } from './can';
export {
  classifyError,
  errorCode,
  errorDetail,
  errorReference,
  isFeatureDisabled,
  problemDescription,
  retryAfterSeconds,
  shortReference,
  type ProblemKind,
} from './errors';
export { LogViewer, type LogLine } from './log-viewer/log-viewer';
export { PageHeader } from './page-header';
export { ProblemReference } from './problem-reference';
export {
  PermissionsContext,
  useCan,
  usePermission,
  type PermissionVerdict,
  type PermissionsContextValue,
  type ResourceRef,
} from './permissions';
export { PermissionsProvider } from './permissions-provider';
export { ResourceDetailPage, type DetailQueryState, type DetailTab } from './resource-detail-page';
export { ResourceForm, type ResourceFormProps } from './resource-form';
export {
  asPage,
  ResourceListPage,
  type ListColumn,
  type ListFilter,
  type ListPagination,
  type ListPrimaryAction,
  type ListQueryState,
} from './resource-list-page';
export { ResourceState, ResourceStateSkeleton, type ResourceStateKind } from './resource-state';
export { RUN_STATUSES, STATUS_TONES, StatusBadge, type RunStatus, type StatusTone } from './status-badge';
export { Wizard, type WizardStep } from './wizard';
export { validateCron, type CronProblem } from './form/cron';
export {
  visibleFields,
  type FieldColumn,
  type FieldKind,
  type FieldOption,
  type FieldSpec,
} from './form/field-spec';
export { useResourceForm, type FieldErrors, type FormApi, type FormValues } from './form/form-state';
export { FormFields } from './form/form-fields';
export { LABEL_KEY, labelsField, labelsPayload, labelsSchema, labelsValue, parseLabels } from './form/labels';
