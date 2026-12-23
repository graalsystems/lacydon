// SPDX-License-Identifier: Apache-2.0
import { useTranslation } from 'react-i18next';
import { Badge } from '@/components/ui/badge';
import type { ModelStage } from './model-stage';

/** Tone of each stage: a state, hence the status tones — always with its label, never alone. */
const TONE = {
  None: 'secondary',
  Staging: 'info',
  Production: 'success',
  Archived: 'outline',
} as const satisfies Record<ModelStage, 'secondary' | 'info' | 'success' | 'outline'>;

/** Stage badge of a model version (`metadata.stage`, convention of `model-stage.ts`). */
export function ModelStageBadge({ stage }: { stage: ModelStage }) {
  const { t } = useTranslation();
  return (
    <Badge variant={TONE[stage]} data-stage={stage}>
      {t(`ml.stages.values.${stage}`)}
    </Badge>
  );
}
