// SPDX-License-Identifier: Apache-2.0
import type { ActivityData } from './social-api';

/**
 * Where an activity leads: the screen of its target, filed under its project (`/$tenant/projects/$p/…`),
 * and, for a job run, the run screen. A DELETED resource (`*deletion`) or one with no known project leads
 * nowhere: a link to a 404 would be worse than a plain name. Pure, tested.
 */
export function targetHref(tenantId: string, data: ActivityData | undefined): string | undefined {
  const target = data?.target;
  if (!target?.id || !target.type || (data?.verb ?? '').endsWith('deletion')) return undefined;
  const project = data?.parent?.type === 'project' ? data.parent.id : undefined;
  const base = `/${tenantId}/projects`;
  switch (target.type) {
    case 'project':
      return `${base}/${target.id}`;
    case 'job':
      return project ? `${base}/${project}/jobs/${target.id}` : undefined;
    case 'workflow':
      return project ? `${base}/${project}/workflows/${target.id}` : undefined;
    case 'experiment':
      return project ? `${base}/${project}/experiments/${target.id}` : undefined;
    case 'endpoint':
      return project ? `${base}/${project}/endpoints/${target.id}` : undefined;
    default:
      return undefined;
  }
}

/** The run of a `jobrun` (the only run screen reachable through its job id alone). */
export function runHref(tenantId: string, data: ActivityData | undefined): string | undefined {
  const project = data?.parent?.type === 'project' ? data.parent.id : undefined;
  if (data?.verb !== 'jobrun' || !project || !data.target?.id || !data.run?.id) return undefined;
  return `/${tenantId}/projects/${project}/jobs/${data.target.id}/runs/${data.run.id}`;
}
