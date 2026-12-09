// SPDX-License-Identifier: Apache-2.0
import { isPlatformAdmin } from './auth-service';
import { useSession } from './auth-store';

/**
 * L'utilisateur courant est-il administrateur de la PLATEFORME ? Lu sur la session (realm `admin`),
 * sans requête : voir `isPlatformAdmin`. Gouverne le sélecteur d'organisation de `ConsoleShell`
 * (`GET /tenants` n'est demandé qu'à lui) et les gestes réservés de la facturation (générer une
 * facture, solder une transaction). Le backend refuse de toute façon (403) : ce n'est qu'un masque.
 */
export function usePlatformAdmin(): { isPlatformAdmin: boolean } {
  return { isPlatformAdmin: isPlatformAdmin(useSession()) };
}
