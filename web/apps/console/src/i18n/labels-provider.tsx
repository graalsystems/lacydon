// SPDX-License-Identifier: Apache-2.0
import { GraalLabelsProvider, type PartialLabels } from '@graalsystems/react/labels';
import { useMemo, type ReactNode } from 'react';
import { useTranslation } from 'react-i18next';

/**
 * The texts that the @graalsystems/react components write themselves (accessible names, breadcrumb
 * landmark, logo caption): the library has no hard-coded text, the console gives it its
 * own, translated by i18next. Recomputed when the language changes (`t` changes identity).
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
