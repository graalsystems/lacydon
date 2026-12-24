// SPDX-License-Identifier: Apache-2.0
import { isPlatformAdmin } from './auth-service';
import { useSession } from './auth-store';

/**
 * Is the current user a PLATFORM administrator? Read from the session (realm `admin`),
 * without a request: see `isPlatformAdmin`. Governs the organization selector of `ConsoleShell`
 * (`GET /tenants` is only requested for them) and the reserved billing gestures (generate an
 * invoice, settle a transaction). The backend refuses anyway (403): this is only a mask.
 */
export function usePlatformAdmin(): { isPlatformAdmin: boolean } {
  return { isPlatformAdmin: isPlatformAdmin(useSession()) };
}
