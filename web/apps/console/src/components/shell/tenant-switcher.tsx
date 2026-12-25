// SPDX-License-Identifier: Apache-2.0
import { CheckIcon, ChevronsUpDownIcon, SettingsIcon } from 'lucide-react';
import { useTranslation } from 'react-i18next';
import { Button } from '@/components/ui/button';
import {
  DropdownMenu,
  DropdownMenuContent,
  DropdownMenuItem,
  DropdownMenuLabel,
  DropdownMenuSeparator,
  DropdownMenuTrigger,
} from '@/components/ui/dropdown-menu';
import { cn } from '@/lib/utils';
import type { Tenant } from './types';

export function TenantAvatar({ name }: { name: string }) {
  return (
    <span className="inline-flex size-5 shrink-0 items-center justify-center rounded-md bg-primary-subtle font-mono text-2xs font-semibold text-primary-text uppercase">
      {name.slice(0, 1)}
    </span>
  );
}

/** Tenant selector (one Keycloak realm per tenant). The current tenant lives in the URL (/$tenant/…). */
export function TenantSwitcher({
  tenants,
  current,
  onSelect,
  compact,
}: {
  tenants: Tenant[];
  current: Tenant;
  onSelect?: (tenant: Tenant) => void;
  /** More steps follow in the path: in a tight bar, only the avatar is left. */
  compact?: boolean;
}) {
  const { t } = useTranslation();
  return (
    <DropdownMenu>
      <DropdownMenuTrigger asChild>
        <Button
          variant="ghost"
          size="sm"
          className="gap-2 px-1.5 text-foreground"
          aria-label={t('topbar.switchTenant')}
        >
          <TenantAvatar name={current.name} />
          <span
            className={cn(
              'font-medium',
              compact && 'group-data-[fold=2]/path:hidden group-data-[fold=3]/path:hidden',
            )}
          >
            {current.name}
          </span>
          <ChevronsUpDownIcon
            className={cn(
              'size-3.5 text-muted-foreground',
              compact && 'group-data-[fold=2]/path:hidden group-data-[fold=3]/path:hidden',
            )}
          />
        </Button>
      </DropdownMenuTrigger>
      <DropdownMenuContent align="start" className="w-64">
        <DropdownMenuLabel>{t('topbar.tenant')}</DropdownMenuLabel>
        {tenants.map((tenant) => (
          <DropdownMenuItem key={tenant.id} onSelect={() => onSelect?.(tenant)}>
            <TenantAvatar name={tenant.name} />
            <span className="flex-1">{tenant.name}</span>
            <span className="font-mono text-2xs text-muted-foreground">{tenant.realm}</span>
            {tenant.id === current.id && <CheckIcon className="text-signal-text" />}
          </DropdownMenuItem>
        ))}
        <DropdownMenuSeparator />
        <DropdownMenuItem>
          <SettingsIcon />
          {t('topbar.manageTenants')}
        </DropdownMenuItem>
      </DropdownMenuContent>
    </DropdownMenu>
  );
}
