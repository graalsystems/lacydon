// SPDX-License-Identifier: Apache-2.0
import { Toaster as GraalToaster, type ToasterProps } from '@graalsystems/react/sonner';
import { useTheme } from '@/theme/theme-provider';

/**
 * Le `Toaster` de @graalsystems/react, avec le mode de la console : le design system ne connaît pas le
 * ThemeProvider (il prend une prop `theme`, « system » par défaut), la console lui passe le mode résolu.
 */
const Toaster = ({ ...props }: ToasterProps) => {
  const { mode } = useTheme();
  return <GraalToaster theme={mode} {...props} />;
};

export { Toaster };
