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
/** Un favicon par thème : un seul aujourd'hui (graal-night), l'entrée d'une marque blanche demain. */
const FAVICONS: Record<ThemeId, string> = { 'graal-night': faviconGraal };

/** Ce qui est mémorisé : le thème et la PRÉFÉRENCE de mode (`system` compris). */
type Stored = { theme: ThemeId; mode: ModePreference };
/** Ce qui est appliqué : `mode` est toujours résolu (`dark` | `light`). */
type ThemeState = { theme: ThemeId; mode: Mode; preference: ModePreference };
type ThemeContextValue = ThemeState & {
  setTheme: (theme: ThemeId) => void;
  setMode: (mode: ModePreference) => void;
};

const ThemeContext = createContext<ThemeContextValue | null>(null);

/** Le thème posé sur <html> : celui du déploiement s'il y en a un (`deployment-theme.ts`), sinon le choix mémorisé. */
const appliedThemeId = (theme: ThemeId): string => deploymentTheme()?.id ?? theme;

/** Le mode quand rien n'est mémorisé : celui du thème de déploiement, sinon DEFAULT_MODE. */
const defaultMode = (): Mode => deploymentTheme()?.defaultMode ?? DEFAULT_MODE;

function readStored(): Stored {
  try {
    const raw = JSON.parse(localStorage.getItem(STORAGE_KEY) ?? '{}') as Record<string, unknown>;
    return {
      // Un identifiant inconnu — `or`, `ultraviolet`, `signal`, les trois directions de J2 retirées
      // le 2026-09-28, et `graal`, le thème Graphite remplacé par `graal-night` à l'adoption du design
      // system — retombe sur le défaut, sans erreur : il est encore dans des navigateurs.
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
  // Le logo d'une marque (`applyBrandIcon`) prime sur l'icône du thème.
  if (link.hasAttribute('data-brand-icon')) return;
  // Le favicon d'un thème de déploiement remplace celui de graal-night.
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
 * Applique le thème mémorisé (ou DEFAULT_THEME / DEFAULT_MODE) AVANT le premier rendu.
 * Appelé une fois depuis main.tsx : `index.html` ne fige aucun thème, et le thème par défaut
 * reste un seul changement dans `src/theme/themes.ts`.
 */
export function applyStoredTheme(): ThemeState {
  const stored = readStored();
  const mode = resolveMode(stored.mode);
  applyTheme(appliedThemeId(stored.theme), mode);
  setFavicon(stored.theme);
  return { theme: stored.theme, mode, preference: stored.mode };
}

/**
 * Thème (graal-night) × sombre / clair / système, appliqué sur <html data-theme data-mode> et
 * persisté (localStorage). La direction visuelle n'est plus un choix de l'utilisateur.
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
      // stockage indisponible (navigation privée) : thème non persisté
    }
  }, [stored, mode]);

  // Mises à jour fonctionnelles : setTheme et setMode appelés dans le même commit
  // ne s'écrasent pas l'un l'autre (le design lab pilote les deux depuis l'URL).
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
  if (!ctx) throw new Error('useTheme doit être utilisé sous <ThemeProvider>.');
  return ctx;
}

/** Le mode résolu, sans exiger le ThemeProvider (une coquille rendue seule, un test) : sombre sans lui. */
// Même exception que `useTheme` : le hook vit avec le contexte qu'il lit.
// eslint-disable-next-line react-refresh/only-export-components
export function useThemeMode(): Mode {
  return useContext(ThemeContext)?.mode ?? DEFAULT_MODE;
}
