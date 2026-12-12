// SPDX-License-Identifier: Apache-2.0
import { deploymentBrand } from '@/features/branding/deployment-theme';
import { useThemeMode } from '@/theme/theme-provider';

/** La marque du thème de déploiement pour le mode courant (le logo suit le mode), `undefined` sans thème. */
export function useDeploymentBrand(): { brandName?: string; logoUrl?: string } | undefined {
  return deploymentBrand(useThemeMode());
}
