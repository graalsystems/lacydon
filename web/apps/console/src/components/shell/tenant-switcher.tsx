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
import type { Tenant } from './types';

export function TenantAvatar({ name }: { name: string }) {
  return (
    <span className="inline-flex size-5 shrink-0 items-center justify-center rounded-md bg-primary-subtle font-mono text-2xs font-semibold text-primary-text uppercase">
      {name.slice(0, 1)}
    </span>
  );
}

/** Sélecteur de tenant (un realm Keycloak par tenant). Le tenant courant vit dans l'URL (/$tenant/…). */
export function TenantSwitcher({
  tenants,
  current,
  onSelect,
}: {
  tenants: Tenant[];
  current: Tenant;
  onSelect?: (tenant: Tenant) => void;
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
          <span className="font-medium">{current.name}</span>
          <ChevronsUpDownIcon className="size-3.5 text-muted-foreground" />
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
