// SPDX-License-Identifier: Apache-2.0
import faviconGraal from '@graalsystems/brand/logos/favicon-graal.svg?url';
import { applyTheme } from '@graalsystems/theme/dom';
import {
  createContext,
  useContext,
  useEffect,
  useMemo,
  useState,
  useSyncExternalStore,
  type ReactNode,
} from 'react';
import { deploymentTheme } from '@/features/branding/deployment-theme';
import {
  isModePreference,
  resolveMode,
  subscribeSystemMode,
  systemMode,
  type ModePreference,
} from './mode-preference';
import { DEFAULT_MODE, DEFAULT_THEME, isThemeId, type Mode, type ThemeId } from './themes';

const STORAGE_KEY = 'graal.theme';
/** One favicon per theme: only one today (graal-night), a white label's entry tomorrow. */
const FAVICONS: Record<ThemeId, string> = { 'graal-night': faviconGraal };

/** What is saved: the theme and the mode PREFERENCE (`system` included). */
type Stored = { theme: ThemeId; mode: ModePreference };
/** What is applied: `mode` is always resolved (`dark` | `light`). */
type ThemeState = { theme: ThemeId; mode: Mode; preference: ModePreference };
type ThemeContextValue = ThemeState & {
  setTheme: (theme: ThemeId) => void;
  setMode: (mode: ModePreference) => void;
};

const ThemeContext = createContext<ThemeContextValue | null>(null);

/** The theme set on <html>: the deployment's if there is one (`deployment-theme.ts`), otherwise the saved choice. */
const appliedThemeId = (theme: ThemeId): string => deploymentTheme()?.id ?? theme;

/** The mode when nothing is saved: the deployment theme's, otherwise DEFAULT_MODE. */
const defaultMode = (): Mode => deploymentTheme()?.defaultMode ?? DEFAULT_MODE;

function readStored(): Stored {
  try {
    const raw = JSON.parse(localStorage.getItem(STORAGE_KEY) ?? '{}') as Record<string, unknown>;
    return {
      // An unknown identifier — `or`, `ultraviolet`, `signal`, the three J2 directions removed
      // on 2026-09-28, and `graal`, the Graphite theme replaced by `graal-night` when the design
      // system was adopted — falls back to the default, without error: it is still in some browsers.
      theme: isThemeId(raw['theme']) ? raw['theme'] : DEFAULT_THEME,
      mode: isModePreference(raw['mode']) ? raw['mode'] : defaultMode(),
    };
  } catch {
    return { theme: DEFAULT_THEME, mode: defaultMode() };
  }
}

function setFavicon(theme: ThemeId) {
  let link = document.querySelector<HTMLLinkElement>('link[rel="icon"]');
  if (!link) {
    link = document.createElement('link');
    link.rel = 'icon';
    document.head.append(link);
  }
  // A brand's logo (`applyBrandIcon`) takes precedence over the theme's icon.
  if (link.hasAttribute('data-brand-icon')) return;
  // The favicon of a deployment theme replaces graal-night's.
  const deployed = deploymentTheme()?.favicon;
  if (deployed) {
    link.removeAttribute('type');
    link.href = deployed;
    return;
  }
  link.type = 'image/svg+xml';
  link.href = FAVICONS[theme];
}

/**
 * Applies the saved theme (or DEFAULT_THEME / DEFAULT_MODE) BEFORE the first render.
 * Called once from main.tsx: `index.html` hard-codes no theme, and the default theme
 * remains a single change in `src/theme/themes.ts`.
 */
export function applyStoredTheme(): ThemeState {
  const stored = readStored();
  const mode = resolveMode(stored.mode);
  applyTheme(appliedThemeId(stored.theme), mode);
  setFavicon(stored.theme);
  return { theme: stored.theme, mode, preference: stored.mode };
}

/**
 * Theme (graal-night) × dark / light / system, applied on <html data-theme data-mode> and
 * persisted (localStorage). The visual direction is no longer a user choice.
 */
export function ThemeProvider({ children }: { children: ReactNode }) {
  const [stored, setStored] = useState<Stored>(readStored);
  const system = useSyncExternalStore(subscribeSystemMode, systemMode, () => DEFAULT_MODE);
  const mode: Mode = stored.mode === 'system' ? system : stored.mode;

  useEffect(() => {
    applyTheme(appliedThemeId(stored.theme), mode);
    setFavicon(stored.theme);
    try {
      localStorage.setItem(STORAGE_KEY, JSON.stringify(stored));
    } catch {
      // storage unavailable (private browsing): theme not persisted
    }
  }, [stored, mode]);

  // Functional updates: setTheme and setMode called in the same commit
  // do not overwrite each other (the design lab drives both from the URL).
  const value = useMemo<ThemeContextValue>(
    () => ({
      theme: stored.theme,
      mode,
      preference: stored.mode,
      setTheme: (next) =>
        setStored((previous) => (previous.theme === next ? previous : { ...previous, theme: next })),
      setMode: (next) =>
        setStored((previous) => (previous.mode === next ? previous : { ...previous, mode: next })),
    }),
    [stored, mode],
  );

  return <ThemeContext.Provider value={value}>{children}</ThemeContext.Provider>;
}

export function useTheme(): ThemeContextValue {
  const ctx = useContext(ThemeContext);
  if (!ctx) throw new Error('useTheme must be used under <ThemeProvider>.');
  return ctx;
}

/** The resolved mode, without requiring the ThemeProvider (a shell rendered alone, a test): dark without it. */
// Same exception as `useTheme`: the hook lives with the context it reads.
// eslint-disable-next-line react-refresh/only-export-components
export function useThemeMode(): Mode {
  return useContext(ThemeContext)?.mode ?? DEFAULT_MODE;
}
