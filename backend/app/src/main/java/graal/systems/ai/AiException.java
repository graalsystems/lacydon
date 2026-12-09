package graal.systems.ai;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

/**
 * Une erreur du contexte {@code ai} qui porte son statut HTTP et son code : la passerelle doit pouvoir
 * rendre un 404 ({@code model_not_found}), un 429 ({@code llm_quota_exceeded}) ou un 502
 * ({@code upstream_unavailable}) — l'{@code InternalException} de la plateforme ne sait rendre que 400,
 * 401 et 403 ({@code RefusalStatus}). Les handlers du contexte la traduisent : format OpenAI sous
 * {@code /llm/v1/}, format graal ({@code Error}) ailleurs.
 */
public class AiException extends RuntimeException {

    private final int status;
    private final String code;
    private final Long retryAfterSeconds;

    public AiException(int status, String code, String message, Long retryAfterSeconds) {
        super(message);
        this.status = status;
        this.code = code;
        this.retryAfterSeconds = retryAfterSeconds;
    }

    public static AiException badRequest(String code, String message) {
        return new AiException(400, code, message, null);
    }

    public static AiException notFound(String code, String message) {
        return new AiException(404, code, message, null);
    }

    public static AiException forbidden(String code, String message) {
        return new AiException(403, code, message, null);
    }

    public static AiException conflict(String code, String message) {
        return new AiException(409, code, message, null);
    }

    public static AiException tooManyRequests(String code, String message, long retryAfterSeconds) {
        return new AiException(429, code, message, Math.max(1, retryAfterSeconds));
    }

    public static AiException upstream(String code, String message) {
        return new AiException(502, code, message, null);
    }

    public int status() {
        return this.status;
    }

    public String code() {
        return this.code;
    }

    public Long retryAfterSeconds() {
        return this.retryAfterSeconds;
    }
}
