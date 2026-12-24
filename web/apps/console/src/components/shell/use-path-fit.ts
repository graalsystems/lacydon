// SPDX-License-Identifier: Apache-2.0
import { useCallback, useLayoutEffect, useRef } from 'react';

/** The last step of the path when it is a page: the one that may be cut. */
const lastPage = (path: HTMLElement) => path.querySelector<HTMLElement>('[data-slot="breadcrumb-page"]');

/** Under this width, a cut name no longer says which page one is on. */
const READABLE = 64;

/**
 * Keeps the breadcrumb on one row, whatever room the bar leaves it. It sets on the `<nav>` the first level
 * at which the path fits, and the styles do the rest (`data-fold`):
 * 0, every step; 1, the middle steps go behind the "…" button; 2, the organisation shrinks to its avatar
 * too; 3, the project to its chip, and the last step is truncated (`data-cut` when it is). If that leaves it
 * unreadable
 * (`data-squeeze`), the slashes and the project's chevrons give it their room.
 *
 * Measured rather than set by a width: whether a path fits depends on its names, some of which arrive
 * after the page. Attributes rather than state, so that a wrong layout is never painted.
 */
export function usePathFit() {
  const ref = useRef<HTMLElement>(null);
  const fit = useCallback(() => {
    const path = ref.current;
    const list = path?.firstElementChild;
    if (!path || !list) return;
    delete path.dataset['cut'];
    delete path.dataset['squeeze'];
    for (const level of ['0', '1', '2', '3']) {
      path.dataset['fold'] = level;
      if (list.scrollWidth <= list.clientWidth) break;
    }
    const last = lastPage(path);
    if (!last || last.scrollWidth <= last.clientWidth) return;
    path.dataset['cut'] = '';
    if (last.clientWidth < READABLE) path.dataset['squeeze'] = '';
  }, []);

  useLayoutEffect(fit);
  useLayoutEffect(() => {
    const path = ref.current;
    if (!path) return undefined;
    // Room: the window, the sidebar, the controls on the right. Contents: names resolved late, fonts.
    const room = typeof ResizeObserver === 'undefined' ? undefined : new ResizeObserver(fit);
    room?.observe(path);
    const contents = new MutationObserver(fit);
    contents.observe(path, { childList: true, characterData: true, subtree: true });
    void document.fonts?.ready.then(fit);
    return () => {
      room?.disconnect();
      contents.disconnect();
    };
  }, [fit]);

  /** Whether the last step is cut right now: its full text then belongs in the "…" menu. */
  const isCut = useCallback(() => ref.current?.dataset['cut'] !== undefined, []);
  return { ref, isCut };
}
