// SPDX-License-Identifier: Apache-2.0

/** Room kept beside the active tab: the width of the fade, which would otherwise cover it. */
const MARGIN = 32;

/**
 * Follows a tab list that may be narrower than its tabs: `data-overflow` while it is, `data-more-left` and
 * `data-more-right` for the sides that hide some, and the active tab brought into view when it changes.
 * Scrolls the list alone (`scrollIntoView` would move the page too). Returns the clean-up.
 */
export function scrollableTabs(list: HTMLElement): () => void {
  const edges = () => {
    const hidden = list.scrollWidth - list.clientWidth;
    list.toggleAttribute('data-overflow', hidden > 1);
    list.toggleAttribute('data-more-left', hidden > 1 && list.scrollLeft > 1);
    list.toggleAttribute('data-more-right', hidden > 1 && list.scrollLeft < hidden - 1);
  };
  const reveal = () => {
    edges();
    const active = list.querySelector('[data-state="active"]');
    if (!active || !list.hasAttribute('data-overflow')) return;
    const box = list.getBoundingClientRect();
    const tab = active.getBoundingClientRect();
    if (tab.left < box.left + MARGIN) list.scrollLeft -= box.left + MARGIN - tab.left;
    else if (tab.right > box.right - MARGIN) list.scrollLeft += tab.right - box.right + MARGIN;
    edges();
  };
  // The tab is in the address: once the page has changed, the router puts scrolled boxes back where they
  // were, this list included. So reveal again at the next frame.
  let frame = 0;
  const follow = () => {
    reveal();
    cancelAnimationFrame(frame);
    frame = requestAnimationFrame(reveal);
  };
  const room = typeof ResizeObserver === 'undefined' ? undefined : new ResizeObserver(reveal);
  room?.observe(list);
  const tabs = new MutationObserver(follow);
  tabs.observe(list, {
    childList: true,
    characterData: true,
    subtree: true,
    attributeFilter: ['data-state'],
  });
  list.addEventListener('scroll', edges, { passive: true });
  void document.fonts?.ready.then(reveal);
  reveal();
  return () => {
    cancelAnimationFrame(frame);
    room?.disconnect();
    tabs.disconnect();
    list.removeEventListener('scroll', edges);
  };
}
