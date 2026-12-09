// SPDX-License-Identifier: Apache-2.0
import { LOGO_PARTS, LOGO_VIEWBOX, SIGLE_PATH, SIGLE_VIEWBOX } from '@graal/tokens';
import { useTranslation } from 'react-i18next';
import { cn } from '@/lib/utils';

/**
 * Logo graal : lettres en `currentColor`, ligature « aa » (les deux anneaux du sigle) en signal —
 * le seul aplat de couleur de la marque (Graphite). `signal-text` et pas `signal` : c'est le même
 * lime en sombre, et en clair un olive lisible, là où l'aplat lime ferait 1,3:1 sur le fond.
 * Tracés : @graal/tokens (logo-paths.ts).
 */
export function Wordmark({ className, withTagline = false }: { className?: string; withTagline?: boolean }) {
  const { t } = useTranslation();
  return (
    <svg
      viewBox={LOGO_VIEWBOX}
      className={cn('h-7 w-auto', className)}
      role="img"
      aria-label={t('common.appName')}
    >
      {LOGO_PARTS.filter((part) => withTagline || part.role !== 'tagline').map((part, index) => (
        <path
          key={index}
          d={part.d}
          transform={part.transform}
          className={part.role === 'accent' ? 'fill-signal-text' : 'fill-current'}
        />
      ))}
    </svg>
  );
}

/** Sigle « aa » seul (barre latérale repliée, favicon, avatars d'app). */
export function Sigle({ className }: { className?: string }) {
  const { t } = useTranslation();
  return (
    <svg
      viewBox={SIGLE_VIEWBOX}
      className={cn('h-4 w-auto fill-signal-text', className)}
      role="img"
      aria-label={t('common.appName')}
    >
      <path d={SIGLE_PATH.d} transform={SIGLE_PATH.transform} />
    </svg>
  );
}
