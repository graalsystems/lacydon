// SPDX-License-Identifier: Apache-2.0
import { useEffect, useRef } from 'react';

/** Raccourci ⌘/Ctrl + touche (ex. useHotkey('k', ouvrirPalette)). Ignoré dans les champs de saisie sauf `allowInInputs`. */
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

/** Libellé de la touche modificatrice selon la plateforme. */
export function modKey(): string {
  if (typeof navigator === 'undefined') return '⌘';
  return /Mac|iPhone|iPad/.test(navigator.platform) ? '⌘' : 'Ctrl';
}
