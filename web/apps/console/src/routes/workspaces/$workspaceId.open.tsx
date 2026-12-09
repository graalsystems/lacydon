// SPDX-License-Identifier: Apache-2.0
import { createFileRoute, redirect } from '@tanstack/react-router';
import { lookupDomain } from '@/auth/realm';
import { lastTenant } from '@/auth/session';

/**
 * `/workspaces/<id>/open`, SANS locataire (2026-11-08) : c'est là que l'hôte d'un espace renvoie une navigation sans
 * session (URL collée, signet). graal-api ne peut pas y mettre le locataire — il ne le lit pas sans authentification.
 * Le locataire vient donc d'ici, comme pour la racine : domaine personnalisé, sinon dernière organisation de la
 * session ; à défaut, la connexion, qui revient ici une fois l'organisation choisie.
 */
export const Route = createFileRoute('/workspaces/$workspaceId/open')({
  beforeLoad: async ({ params, location }) => {
    const domain = await lookupDomain(window.location.hostname);
    const tenant = domain?.tenantId ?? lastTenant()?.tenantId;
    if (tenant)
      throw redirect({
        to: '/$tenant/workspaces/$workspaceId/open',
        params: { tenant, workspaceId: params.workspaceId },
        replace: true,
      });
    throw redirect({ to: '/login', search: { returnTo: location.pathname }, replace: true });
  },
});
