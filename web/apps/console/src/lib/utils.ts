// SPDX-License-Identifier: Apache-2.0
import { clsx, type ClassValue } from 'clsx';
import { extendTailwindMerge } from 'tailwind-merge';

/**
 * tailwind-merge doit connaître les tokens graal, sinon `text-table` (taille) serait pris pour une
 * couleur et supprimé par `text-muted-foreground`.
 */
const twMerge = extendTailwindMerge({
  extend: {
    theme: {
      text: ['2xs', 'caption', 'table', 'control', 'body'],
      radius: ['control', 'card'],
    },
  },
});

export function cn(...inputs: ClassValue[]) {
  return twMerge(clsx(inputs));
}
