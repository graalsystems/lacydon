// SPDX-License-Identifier: Apache-2.0
import type { PointerEvent } from 'react';

/**
 * Gives a truncated element its full text as a tooltip, and only while it is truncated. Read from the DOM
 * on hover: a breadcrumb step may be a component that resolves its name later.
 */
export function titleWhenCut({ currentTarget }: PointerEvent<HTMLElement>) {
  if (currentTarget.scrollWidth > currentTarget.clientWidth)
    currentTarget.title = currentTarget.textContent ?? '';
  else currentTarget.removeAttribute('title');
}
