// SPDX-License-Identifier: Apache-2.0
import { useQuery } from '@tanstack/react-query';
import { useEffect } from 'react';
import { applyBrandIcon, applyDocumentTitle, applyPrimaryColor, BRANDED_TOKEN } from './host-brand';
import { brandingOf, styleQuery, type Branding } from './style-api';

export { applyPrimaryColor, BRANDED_TOKEN };

/**
 * La marque du locataire de l'URL (`GET /style`), appliquée tant que l'écran est monté. Un 501, un
 * 403 ou une panne ne cassent rien : la marque graal reste (`brandingOf(undefined)`).
 */
export function useBranding(tenantId: string): Branding {
  const style = useQuery(styleQuery(tenantId));
  const branding = brandingOf(style.data);
  const color = branding.primaryColor;
  const settled = !style.isPending;
  // Pas de nettoyage au démontage : chaque route monte sa propre coquille, et retirer puis reposer la
  // couleur ferait clignoter l'accent à chaque navigation. Tant que le style se lit, rien ne bouge ;
  // ensuite la couleur suit le locataire (retirée s'il n'en a pas).
  useEffect(() => {
    if (settled) applyPrimaryColor(color);
  }, [color, settled]);
  const { brandName, logoUrl } = branding;
  useEffect(() => {
    if (!settled) return;
    applyDocumentTitle(brandName);
    applyBrandIcon(logoUrl);
  }, [brandName, logoUrl, settled]);
  return branding;
}
