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
 * An error of the {@code ai} context that carries its HTTP status and its code: the gateway must be able
 * to return a 404 ({@code model_not_found}), a 429 ({@code llm_quota_exceeded}) or a 502
 * ({@code upstream_unavailable}) — the platform's {@code InternalException} can only return 400,
 * 401 and 403 ({@code RefusalStatus}). The context's handlers translate it: OpenAI format under
 * {@code /llm/v1/}, graal format ({@code Error}) elsewhere.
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
