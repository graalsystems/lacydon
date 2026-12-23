// SPDX-License-Identifier: Apache-2.0
import { useEffect, useRef } from 'react';

/** ⌘/Ctrl + key shortcut (e.g. useHotkey('k', openPalette)). Ignored in input fields except `allowInInputs`. */
export function useHotkey(key: string, handler: () => void, options: { allowInInputs?: boolean } = {}) {
  const handlerRef = useRef(handler);
  useEffect(() => {
    handlerRef.current = handler;
  }, [handler]);

  const { allowInInputs = true } = options;
  useEffect(() => {
    const onKeyDown = (event: KeyboardEvent) => {
      if (!(event.metaKey || event.ctrlKey) || event.key.toLowerCase() !== key.toLowerCase()) return;
      const target = event.target as HTMLElement | null;
      const typing = target?.closest('input, textarea, [contenteditable="true"]');
      if (typing && !allowInInputs) return;
      event.preventDefault();
      handlerRef.current();
    };
    window.addEventListener('keydown', onKeyDown);
    return () => window.removeEventListener('keydown', onKeyDown);
  }, [key, allowInInputs]);
}

/** Label of the modifier key according to the platform. */
export function modKey(): string {
  if (typeof navigator === 'undefined') return '⌘';
  return /Mac|iPhone|iPad/.test(navigator.platform) ? '⌘' : 'Ctrl';
}
