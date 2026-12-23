// SPDX-License-Identifier: Apache-2.0
import { CheckIcon, CircleDashedIcon, TriangleAlertIcon, XIcon, type LucideIcon } from 'lucide-react';
import { useTranslation } from 'react-i18next';
import { Badge } from '@/components/ui/badge';
import { asQualityStatus, type QualityStatus } from './lineage-api';

/**
 * Quality status of a dataset, a table or a run (`passed`, `warning`, `failed`, `unknown`).
 *
 * Not `StatusBadge`: the pattern (frozen) only knows the states of a RUN (`RunStatus`), and its
 * orange says "retrying", not "warning". Same badge, same hue grid
 * (`STATUS_TONES`: passed = success, failed = danger, warning = warning, neutral), an icon on
 * each state (color is never alone, WCAG 1.4.1). Need reported to the owner of the patterns.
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
