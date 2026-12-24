// SPDX-License-Identifier: Apache-2.0
import { useQuery } from '@tanstack/react-query';
import { useEffect } from 'react';
import { applyBrandIcon, applyDocumentTitle, applyPrimaryColor, BRANDED_TOKEN } from './host-brand';
import { brandingOf, styleQuery, type Branding } from './style-api';

export { applyPrimaryColor, BRANDED_TOKEN };

/**
 * The brand of the URL's tenant (`GET /style`), applied while the screen is mounted. A 501, a
 * 403 or an outage break nothing: the graal brand stays (`brandingOf(undefined)`).
 */
export function useBranding(tenantId: string): Branding {
  const style = useQuery(styleQuery(tenantId));
  const branding = brandingOf(style.data);
  const color = branding.primaryColor;
  const settled = !style.isPending;
  // No cleanup on unmount: each route mounts its own shell, and removing then setting the
  // color again would make the accent flash on each navigation. While the style is being read, nothing moves;
  // then the color follows the tenant (removed if it has none).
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
