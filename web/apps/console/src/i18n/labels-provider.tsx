// SPDX-License-Identifier: Apache-2.0
import { GraalLabelsProvider, type PartialLabels } from '@graalsystems/react/labels';
import { useMemo, type ReactNode } from 'react';
import { useTranslation } from 'react-i18next';

/**
 * Les textes que les composants de @graalsystems/react écrivent eux-mêmes (noms accessibles, repère du fil
 * d'Ariane, légende du logo) : la bibliothèque n'a aucun texte en dur, la console lui donne les
 * siens, traduits par i18next. Recalculés quand la langue change (`t` change d'identité).
 */
export function ConsoleLabelsProvider({ children }: { children: ReactNode }) {
  const { t } = useTranslation();
  const labels = useMemo<PartialLabels>(
    () => ({
      close: t('common.close'),
      moreActions: t('common.moreActions'),
      copy: t('common.copy'),
      copied: t('common.copied'),
      copyFailed: t('common.copyFailed'),
      loading: t('common.loading'),
      navigation: t('nav.label'),
      collapse: t('nav.collapse'),
      expand: t('nav.expand'),
      breadcrumb: t('topbar.breadcrumb'),
      logo: t('common.appName'),
    }),
    [t],
  );
  return <GraalLabelsProvider labels={labels}>{children}</GraalLabelsProvider>;
}
