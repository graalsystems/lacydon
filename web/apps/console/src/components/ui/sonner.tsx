// SPDX-License-Identifier: Apache-2.0
import { Toaster as GraalToaster } from '@graal/react/sonner';
import type { ComponentProps } from 'react';
import { useTheme } from '@/theme/theme-provider';

/**
 * Le `Toaster` de @graal/react, avec le mode de la console : le design system ne connaît pas le
 * ThemeProvider (il prend une prop `theme`, « system » par défaut), la console lui passe le mode résolu.
 */
const Toaster = ({ ...props }: ComponentProps<typeof GraalToaster>) => {
  const { mode } = useTheme();
  return <GraalToaster theme={mode} {...props} />;
};

export { Toaster };
