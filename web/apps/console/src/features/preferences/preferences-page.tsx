// SPDX-License-Identifier: Apache-2.0
import { MonitorIcon, MoonIcon, SunIcon } from 'lucide-react';
import { useId, type ReactNode } from 'react';
import { useTranslation } from 'react-i18next';
import { PageHeader } from '@/components/patterns';
import { ToggleGroup, ToggleGroupItem } from '@/components/ui/toggle-group';
import { LANGUAGES, type Language } from '@/i18n';
import { isModePreference, type ModePreference } from '@/theme/mode-preference';
import { useTheme } from '@/theme/theme-provider';

const MODES: {
  value: ModePreference;
  icon: typeof SunIcon;
  label: 'topbar.dark' | 'topbar.light' | 'topbar.system';
}[] = [
  { value: 'dark', icon: MoonIcon, label: 'topbar.dark' },
  { value: 'light', icon: SunIcon, label: 'topbar.light' },
  { value: 'system', icon: MonitorIcon, label: 'topbar.system' },
];

const isLanguage = (value: string): value is Language => (LANGUAGES as readonly string[]).includes(value);

/**
 * Preferences (README porting #93, legacy `preferences`): the display mode and the language of the
 * console, applied at once and kept in this browser — `graal.theme` by `ThemeProvider`,
 * `graal.lang` by the i18next language detector. No request: these are workstation settings,
 * not account settings (the contract has no user preferences).
 *
 * The legacy had a second toggle, "Show the home page": the console has no home page to
 * hide (the entry leads to the overview of the last project), so it is not ported.
 * The same settings stay reachable in one action from the user menu and the ⌘K palette.
 */
export function PreferencesPage({ children }: { children?: ReactNode }) {
  const { t, i18n } = useTranslation();
  const { preference, setMode } = useTheme();
  const language = i18n.resolvedLanguage ?? 'en';

  return (
    <div className="mx-auto max-w-3xl space-y-6 px-6 py-5" data-testid="preferences">
      <PageHeader title={t('preferences.title')} description={t('preferences.subtitle')} />
      <Section title={t('preferences.theme.title')} description={t('preferences.theme.description')}>
        {(labelledBy) => (
          <ToggleGroup
            type="single"
            variant="outline"
            size="sm"
            value={preference}
            onValueChange={(next: string) => {
              if (isModePreference(next)) setMode(next);
            }}
            aria-labelledby={labelledBy}
            data-testid="preferences-theme"
          >
            {MODES.map((mode) => (
              <ToggleGroupItem
                key={mode.value}
                value={mode.value}
                className="gap-1.5"
                data-testid={`preferences-theme-${mode.value}`}
              >
                <mode.icon aria-hidden />
                {t(mode.label)}
              </ToggleGroupItem>
            ))}
          </ToggleGroup>
        )}
      </Section>
      <Section title={t('preferences.language.title')} description={t('preferences.language.description')}>
        {(labelledBy) => (
          <ToggleGroup
            type="single"
            variant="outline"
            size="sm"
            value={language}
            onValueChange={(next: string) => {
              if (isLanguage(next)) void i18n.changeLanguage(next);
            }}
            aria-labelledby={labelledBy}
            data-testid="preferences-language"
          >
            {LANGUAGES.map((lng) => (
              <ToggleGroupItem key={lng} value={lng} lang={lng} data-testid={`preferences-language-${lng}`}>
                {t(`preferences.language.names.${lng}`)}
              </ToggleGroupItem>
            ))}
          </ToggleGroup>
        )}
      </Section>
      <p className="text-2xs text-muted-foreground">{t('preferences.stored')}</p>
      {/* What the account adds under the settings of this browser (personal tokens). */}
      {children}
    </div>
  );
}

function Section({
  title,
  description,
  children,
}: {
  title: string;
  description: string;
  children: (labelledBy: string) => ReactNode;
}) {
  const id = useId();
  return (
    <section aria-labelledby={id} className="space-y-3 rounded-xl border bg-surface-1 px-4 py-4">
      <div className="space-y-1">
        <h2 id={id} className="text-body font-semibold text-foreground">
          {title}
        </h2>
        <p className="text-control text-muted-foreground">{description}</p>
      </div>
      {children(id)}
    </section>
  );
}
