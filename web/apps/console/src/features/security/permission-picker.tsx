// SPDX-License-Identifier: Apache-2.0
import { useTranslation } from 'react-i18next';
import { Checkbox } from '@/components/ui/checkbox';
import { actionLabel, groupPermissions, resourceLabel } from './permission-labels';

/** The permissions of the catalogue, ticked one by one, resource by resource. */
export function PermissionPicker({
  catalogue,
  selected,
  onChange,
  disabled,
}: {
  catalogue: readonly string[];
  selected: readonly string[];
  onChange: (permissions: string[]) => void;
  disabled?: boolean;
}) {
  const { t } = useTranslation();
  const chosen = new Set(selected);

  const toggle = (permission: string, on: boolean) => {
    const next = new Set(chosen);
    if (on) next.add(permission);
    else next.delete(permission);
    onChange([...next]);
  };

  return (
    <div className="grid gap-x-8 gap-y-4 sm:grid-cols-2" data-testid="permission-picker">
      {groupPermissions(catalogue).map((group) => (
        <fieldset key={group.resource} className="space-y-1.5" disabled={disabled}>
          <legend className="text-control font-medium text-foreground">
            {resourceLabel(t, group.resource)}
          </legend>
          <div className="flex flex-wrap gap-x-4 gap-y-1.5">
            {group.permissions.map(({ permission, action }) => (
              <label
                key={permission}
                className="inline-flex items-center gap-1.5 text-control"
                title={permission}
              >
                <Checkbox
                  checked={chosen.has(permission)}
                  onCheckedChange={(on) => toggle(permission, on === true)}
                  disabled={disabled}
                  aria-label={`${resourceLabel(t, group.resource)}: ${actionLabel(t, action)}`}
                  data-permission={permission}
                />
                {actionLabel(t, action)}
              </label>
            ))}
          </div>
        </fieldset>
      ))}
    </div>
  );
}
