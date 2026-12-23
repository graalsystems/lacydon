// SPDX-License-Identifier: Apache-2.0
import { Toaster as GraalToaster, type ToasterProps } from '@graalsystems/react/sonner';
import { useTheme } from '@/theme/theme-provider';

/**
 * The `Toaster` of @graalsystems/react, with the console mode: the design system does not know the
 * ThemeProvider (it takes a `theme` prop, "system" by default), the console passes it the resolved mode.
 */
const Toaster = ({ ...props }: ToasterProps) => {
  const { mode } = useTheme();
  return <GraalToaster theme={mode} {...props} />;
};

export { Toaster };
