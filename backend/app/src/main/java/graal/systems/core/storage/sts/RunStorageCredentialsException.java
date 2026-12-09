package graal.systems.core.storage.sts;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import java.time.Duration;

/**
 * Pourquoi un run n'a pas reçu d'identifiants temporaires ([ADR 0101]). Le message ne porte jamais un secret ni
 * le corps d'une réponse du stockage : la raison, et ce qui la lève.
 */
public class RunStorageCredentialsException extends RuntimeException {

    public enum Reason {
        /** {@code graal.storage.sts.enabled} faux. */
        DISABLED(false),
        /** La portée ne tient pas dans une politique de session sûre (2048 octets, ARN courtes). Aucun appel. */
        SCOPE_TOO_LARGE(false),
        /** Un bucket du run n'est pas sur le stockage du STS : ses identifiants n'y vaudraient rien. Aucun appel. */
        NOT_ON_PLATFORM_STORE(false),
        /** Le STS a refusé (rôle absent, confiance, politique) : configuration, pas de reprise. */
        DENIED(false),
        /** Le plafond d'appels simultanés ou par seconde est atteint : aucun appel, le run échoue nommé. */
        THROTTLED(true),
        /** Le STS ne répond pas (réseau, 5xx, délai), après les reprises bornées. */
        UNAVAILABLE(true),
        /** Trop d'échecs consécutifs : le disjoncteur est ouvert, aucun appel jusqu'à sa refermeture. */
        CIRCUIT_OPEN(true);

        private final boolean transientFailure;

        Reason(boolean transientFailure) {
            this.transientFailure = transientFailure;
        }

        /** Vrai pour un refus qu'un nouvel essai PLUS TARD peut lever (503 + Retry-After), faux sinon (400). */
        public boolean isTransient() {
            return this.transientFailure;
        }
    }

    private final Reason reason;
    private final Duration retryAfter;

    public RunStorageCredentialsException(Reason reason, String message) {
        this(reason, message, null);
    }

    public RunStorageCredentialsException(Reason reason, String message, Duration retryAfter) {
        super(reason + ": " + message);
        this.reason = reason;
        this.retryAfter = retryAfter;
    }

    public Reason reason() {
        return this.reason;
    }

    /** Le délai à annoncer ({@code Retry-After}) pour un refus transitoire, sinon {@code null}. */
    public Duration retryAfter() {
        return this.retryAfter;
    }
}
