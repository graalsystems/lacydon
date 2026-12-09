// SPDX-License-Identifier: Apache-2.0
import { CheckIcon, CircleDashedIcon, TriangleAlertIcon, XIcon, type LucideIcon } from 'lucide-react';
import { useTranslation } from 'react-i18next';
import { Badge } from '@/components/ui/badge';
import { asQualityStatus, type QualityStatus } from './lineage-api';

/**
 * Statut de qualité d'un jeu, d'une table ou d'un run (`passed`, `warning`, `failed`, `unknown`).
 *
 * Pas `StatusBadge` : le pattern (gelé) ne connaît que les états d'un RUN (`RunStatus`), et son
 * orange dit « nouvelle tentative », pas « avertissement ». Même pastille, même grille de teintes
 * (`STATUS_TONES` : réussi = success, échec = danger, avertissement = warning, neutre), une icône à
 * chaque état (la couleur n'est jamais seule, WCAG 1.4.1). Besoin signalé au propriétaire des patterns.
 */
const TONES: Record<
  QualityStatus,
  { variant: 'success' | 'warning' | 'destructive' | 'secondary'; icon: LucideIcon }
> = {
  passed: { variant: 'success', icon: CheckIcon },
  warning: { variant: 'warning', icon: TriangleAlertIcon },
  failed: { variant: 'destructive', icon: XIcon },
  unknown: { variant: 'secondary', icon: CircleDashedIcon },
};

export function QualityBadge({ status }: { status: string | undefined }) {
  const { t } = useTranslation();
  const known = asQualityStatus(status);
  if (!known)
    return status ? (
      <Badge variant="secondary" data-quality={status}>
        {status}
      </Badge>
    ) : null;
  const { variant, icon: Icon } = TONES[known];
  return (
    <Badge variant={variant} data-quality={known}>
      <Icon strokeWidth={2.5} aria-hidden />
      {t(`quality.statuses.${known}`)}
    </Badge>
  );
}
