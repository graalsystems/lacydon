// SPDX-License-Identifier: Apache-2.0
import { isMode, type Mode } from './themes';

/**
 * What the user chooses: a mode, or "follow the system". What is set on
 * `<html data-mode>` remains a `Mode` (`dark` | `light`): "system" is resolved at render time.
 */
export const MODE_PREFERENCES = ['dark', 'light', 'system'] as const;
export type ModePreference = (typeof MODE_PREFERENCES)[number];

export function isModePreference(value: unknown): value is ModePreference {
  return value === 'system' || isMode(value);
}

const SYSTEM_LIGHT = '(prefers-color-scheme: light)';

/** System mode; dark where `matchMedia` does not exist (jsdom, old browsers). */
export function systemMode(): Mode {
  return typeof window.matchMedia === 'function' && window.matchMedia(SYSTEM_LIGHT).matches
    ? 'light'
    : 'dark';
}

/** Subscription for `useSyncExternalStore`: follows the system's theme changes. */
export function subscribeSystemMode(onChange: () => void): () => void {
  if (typeof window.matchMedia !== 'function') return () => undefined;
  const query = window.matchMedia(SYSTEM_LIGHT);
  query.addEventListener('change', onChange);
  return () => query.removeEventListener('change', onChange);
}

export function resolveMode(preference: ModePreference): Mode {
  return preference === 'system' ? systemMode() : preference;
}
