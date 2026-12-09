// SPDX-License-Identifier: Apache-2.0
import { useTranslation } from 'react-i18next';
import { Badge } from '@/components/ui/badge';
import type { ModelStage } from './model-stage';

/** Ton de chaque étape : un état, donc les tons de statut — toujours avec son libellé, jamais seuls. */
const TONE = {
  None: 'secondary',
  Staging: 'info',
  Production: 'success',
  Archived: 'outline',
} as const satisfies Record<ModelStage, 'secondary' | 'info' | 'success' | 'outline'>;

/** Badge d'étape d'une version de modèle (`metadata.stage`, convention de `model-stage.ts`). */
export function ModelStageBadge({ stage }: { stage: ModelStage }) {
  const { t } = useTranslation();
  return (
    <Badge variant={TONE[stage]} data-stage={stage}>
      {t(`ml.stages.values.${stage}`)}
    </Badge>
  );
}
