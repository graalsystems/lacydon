package graal.systems.core;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

/**
 * Un service INTERNE de la plateforme (le serveur MLflow derrière le registre de modèles, par exemple)
 * ne répond pas : {@code RefusalStatus} la sort en <strong>503</strong>, avec le code nommé de l'erreur
 * ({@code SERVICE_UNAVAILABLE}). Ce n'est ni une erreur de l'appelant (400) ni une fonction coupée
 * (501) : la fonction est là, son serveur est momentanément injoignable (ADR 0042).
 */
public class ServiceUnavailableException extends InternalException {

    public static final String CODE = "SERVICE_UNAVAILABLE";

    /** Secondes à attendre, rendues en {@code Retry-After} par {@code RefusalStatus} ; {@code null} : pas d'en-tête. */
    private final Integer retryAfterSeconds;

    public ServiceUnavailableException(String service) {
        super(error(service));
        this.retryAfterSeconds = null;
    }

    /**
     * Une erreur NOMMÉE et passagère (2026-10-30 : {@code DATAWAREHOUSE_STARTING}, un moteur SQL dédié qui démarre) :
     * 503 avec son propre code et {@code Retry-After}.
     */
    public ServiceUnavailableException(Error error, int retryAfterSeconds) {
        super(error);
        this.retryAfterSeconds = retryAfterSeconds;
    }

    public Integer getRetryAfterSeconds() {
        return this.retryAfterSeconds;
    }

    private static Error error(String service) {
        Error error = new Error();
        error.setCode(CODE);
        error.setMessage("The %s service is unavailable, retry later".formatted(service));
        return error;
    }
}
