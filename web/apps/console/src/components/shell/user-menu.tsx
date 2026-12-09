// SPDX-License-Identifier: Apache-2.0
import {
  BellRingIcon,
  BookOpenIcon,
  FileCode2Icon,
  LanguagesIcon,
  ScaleIcon,
  LogOutIcon,
  MonitorIcon,
  MoonIcon,
  SlidersHorizontalIcon,
  SunIcon,
  SunMoonIcon,
  UserIcon,
} from 'lucide-react';
import { useTranslation } from 'react-i18next';
import { Avatar, AvatarFallback } from '@/components/ui/avatar';
import { Button } from '@/components/ui/button';
import {
  DropdownMenu,
  DropdownMenuContent,
  DropdownMenuGroup,
  DropdownMenuItem,
  DropdownMenuLabel,
  DropdownMenuRadioGroup,
  DropdownMenuRadioItem,
  DropdownMenuSeparator,
  DropdownMenuSub,
  DropdownMenuSubContent,
  DropdownMenuSubTrigger,
  DropdownMenuTrigger,
} from '@/components/ui/dropdown-menu';
import { LANGUAGES } from '@/i18n';
import { isModePreference } from '@/theme/mode-preference';
import { useTheme } from '@/theme/theme-provider';
import type { CurrentUser } from './types';

/**
 * `onOpenProfile` (volet social, 2026-10-06) : « Profil » ouvre « Mon fil » (timeline personnelle),
 * « Abonnements » la liste de ce que l'utilisateur suit. `onOpenPreferences` (2026-10-23) :
 * « Préférences » ouvre l'écran des réglages de la console (thème, langue). Absents (design lab) :
 * entrées inertes, comme avant.
 */
export function UserMenu({
  user,
  onSignOut,
  onOpenProfile,
  onOpenPreferences,
  onOpenApiDocs,
}: {
  user: CurrentUser;
  onSignOut?: () => void;
  onOpenProfile?: (tab: 'feed' | 'following') => void;
  onOpenPreferences?: () => void;
  /** Documentation interactive de l'API (D3, 2026-10-27) : absent = entrée masquée (design lab). */
  onOpenApiDocs?: () => void;
}) {
  const { t, i18n } = useTranslation();
  // La direction visuelle n'est plus un choix (Graphite, thème unique) : seul le mode se règle.
  const { preference, setMode } = useTheme();
  return (
    <DropdownMenu>
      <DropdownMenuTrigger asChild>
        <Button variant="ghost" size="icon-sm" className="rounded-full" aria-label={t('topbar.userMenu')}>
          <Avatar size="sm">
            <AvatarFallback className="bg-surface-3 text-2xs font-semibold text-foreground">
              {user.initials}
            </AvatarFallback>
          </Avatar>
        </Button>
      </DropdownMenuTrigger>
      <DropdownMenuContent align="end" className="w-60">
        <DropdownMenuLabel className="flex flex-col gap-0.5 py-1.5">
          <span className="text-sm font-medium text-foreground">{user.name}</span>
          <span className="text-xs font-normal text-muted-foreground">{user.email}</span>
        </DropdownMenuLabel>
        <DropdownMenuSeparator />
        <DropdownMenuGroup>
          <DropdownMenuItem onSelect={() => onOpenProfile?.('feed')} data-testid="user-menu-profile">
            <UserIcon />
            {t('topbar.profile')}
          </DropdownMenuItem>
          <DropdownMenuItem onSelect={() => onOpenProfile?.('following')} data-testid="user-menu-following">
            <BellRingIcon />
            {t('topbar.following')}
          </DropdownMenuItem>
          <DropdownMenuItem onSelect={() => onOpenPreferences?.()} data-testid="user-menu-preferences">
            <SlidersHorizontalIcon />
            {t('topbar.preferences')}
          </DropdownMenuItem>
        </DropdownMenuGroup>
        <DropdownMenuSeparator />
        <DropdownMenuSub>
          <DropdownMenuSubTrigger>
            <SunMoonIcon />
            {t('topbar.theme')}
          </DropdownMenuSubTrigger>
          <DropdownMenuSubContent>
            <DropdownMenuRadioGroup
              value={preference}
              onValueChange={(value) => {
                if (isModePreference(value)) setMode(value);
              }}
            >
              <DropdownMenuRadioItem value="dark">
                <MoonIcon />
                {t('topbar.dark')}
              </DropdownMenuRadioItem>
              <DropdownMenuRadioItem value="light">
                <SunIcon />
                {t('topbar.light')}
              </DropdownMenuRadioItem>
              <DropdownMenuRadioItem value="system">
                <MonitorIcon />
                {t('topbar.system')}
              </DropdownMenuRadioItem>
            </DropdownMenuRadioGroup>
          </DropdownMenuSubContent>
        </DropdownMenuSub>
        <DropdownMenuSub>
          <DropdownMenuSubTrigger>
            <LanguagesIcon />
            {t('topbar.language')}
          </DropdownMenuSubTrigger>
          <DropdownMenuSubContent>
            <DropdownMenuRadioGroup
              value={i18n.resolvedLanguage}
              onValueChange={(lng) => void i18n.changeLanguage(lng)}
            >
              {LANGUAGES.map((lng) => (
                <DropdownMenuRadioItem key={lng} value={lng}>
                  <span className="font-mono text-2xs uppercase">{lng}</span>
                </DropdownMenuRadioItem>
              ))}
            </DropdownMenuRadioGroup>
          </DropdownMenuSubContent>
        </DropdownMenuSub>
        <DropdownMenuItem>
          <BookOpenIcon />
          {t('topbar.documentation')}
        </DropdownMenuItem>
        {onOpenApiDocs && (
          <DropdownMenuItem onSelect={() => onOpenApiDocs()} data-testid="user-menu-api-docs">
            <FileCode2Icon />
            {t('topbar.apiDocs')}
          </DropdownMenuItem>
        )}
        {/* Avis de tiers des logos de technologie (CC BY, MIT, Apache-2.0…) : fichier statique du build. */}
        <DropdownMenuItem asChild data-testid="user-menu-third-party">
          <a
            href={`${import.meta.env.BASE_URL}THIRD_PARTY_NOTICES.txt`}
            target="_blank"
            rel="noopener noreferrer"
          >
            <ScaleIcon />
            {t('topbar.thirdPartyNotices')}
          </a>
        </DropdownMenuItem>
        <DropdownMenuSeparator />
        <DropdownMenuItem variant="destructive" onSelect={() => onSignOut?.()}>
          <LogOutIcon />
          {t('topbar.signOut')}
        </DropdownMenuItem>
      </DropdownMenuContent>
    </DropdownMenu>
  );
}
