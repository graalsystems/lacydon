package graal.systems.system.scheduler.k8s;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.ServiceUnavailableException;
import graal.systems.core.storage.sts.RunStorageCredentialsException;
import graal.systems.system.StandardErrorCodes;

/**
 * Le refus NOMMÉ d'un run qui n'a pas obtenu ses identifiants temporaires ([ADR 0101]) : une panne, un plafond ou le
 * disjoncteur → 503 {@code RUN_STORAGE_CREDENTIALS_UNAVAILABLE} avec {@code Retry-After} (le client sait quand
 * revenir, rien ne réessaie tout seul) ; une configuration ou une portée refusée → 400
 * {@code RUN_STORAGE_CREDENTIALS_REFUSED}. Jamais un repli sur les clés permanentes.
 */
final class RunStorageErrors {

    private RunStorageErrors() {
    }

    static RuntimeException named(RunStorageCredentialsException e) {
        if (e.reason().isTransient()) {
            int seconds = e.retryAfter() == null ? 30 : (int) Math.max(1, Math.min(3600, e.retryAfter().toSeconds()));
            return new ServiceUnavailableException(StandardErrorCodes.RUN_STORAGE_CREDENTIALS_UNAVAILABLE.getError(e.reason(), seconds), seconds);
        }
        return StandardErrorCodes.RUN_STORAGE_CREDENTIALS_REFUSED.wrapAsException(e.getMessage());
    }

    /** Une clé ou un nom de bucket que la portée ne sait pas accorder (joker, nom invalide) : refus, sans appel. */
    static RuntimeException ungrantable(IllegalArgumentException e) {
        return StandardErrorCodes.RUN_STORAGE_CREDENTIALS_REFUSED.wrapAsException(
                "INVALID_SCOPE: " + e.getMessage());
    }
}
