// SPDX-License-Identifier: Apache-2.0
import type { TFunction } from 'i18next';

/**
 * A permission reads `/<resource>/<action>`; built-in roles also carry the patterns `/*` and
 * `/<resource>/*`. Grouping them by resource is what makes a list of a hundred readable.
 */
export type PermissionGroup = { resource: string; permissions: { permission: string; action: string }[] };

export function groupPermissions(permissions: readonly string[]): PermissionGroup[] {
  const groups = new Map<string, PermissionGroup>();
  for (const permission of permissions) {
    const [, resource = '', action = '*'] = permission.split('/');
    const group = groups.get(resource) ?? { resource, permissions: [] };
    group.permissions.push({ permission, action });
    groups.set(resource, group);
  }
  return [...groups.values()];
}

/** An unknown resource or action (a newer server) is shown as is rather than as a missing key. */
export const resourceLabel = (t: TFunction, resource: string): string =>
  t(`security.permissions.resources.${resource === '*' ? 'all' : resource}`, { defaultValue: resource });

export const actionLabel = (t: TFunction, action: string): string =>
  t(`security.permissions.actions.${action === '*' ? 'all' : action}`, { defaultValue: action });
