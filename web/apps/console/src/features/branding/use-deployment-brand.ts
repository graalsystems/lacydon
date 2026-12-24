// SPDX-License-Identifier: Apache-2.0
import { deploymentBrand } from '@/features/branding/deployment-theme';
import { useThemeMode } from '@/theme/theme-provider';

/** The deployment theme's brand for the current mode (the logo follows the mode), `undefined` without a theme. */
export function useDeploymentBrand(): { brandName?: string; logoUrl?: string } | undefined {
  return deploymentBrand(useThemeMode());
}
