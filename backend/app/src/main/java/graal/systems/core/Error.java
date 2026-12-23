package graal.systems.core;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import com.fasterxml.jackson.annotation.JsonInclude;
import lombok.Data;

import java.io.Serializable;
import java.util.List;

@Data
public class Error implements Serializable {

    private String code;

    private String message;

    private String reason;

    private String hint;

    /**
     * Errors attached to a precise field of the request — S3, decision 1 of the contract.
     *
     * <p>{@code NON_EMPTY}: absent from the JSON when there is none. This is what makes the addition
     * backward compatible — a global error comes out exactly as before.</p>
     */
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private List<FieldError> errors;

    /**
     * The id of the failing request, the same as the {@code X-Request-Id} response header: the
     * OpenTelemetry {@code traceId} (without a trace, the server's request id). Filled for
     * SERVER errors — {@code UNKNOWN} (500), {@code DATABASE_BUSY} (503), {@code DATABASE_TIMEOUT}
     * (504) — so that a user can quote a reference and the trace and logs can be found.
     * {@code NON_EMPTY}: absent elsewhere, a caller error comes out exactly as before.
     */
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private String traceId;

    /** The same error, with its request reference. */
    public Error withTraceId(String traceId) {
        this.traceId = traceId;
        return this;
    }

    /** Shortcut: a global error that also points at ONE field. */
    public Error withFieldError(String field) {
        if (field != null && !field.isBlank()) {
            this.errors = List.of(new FieldError(field, getCode(), getMessage()));
        }
        return this;
    }

    public String toString() {
        String message = "[" + getCode() + "] " + getMessage();
        if (getReason() != null) {
            message += " - " + getReason();
        }
        if (getHint() != null) {
            message += " -> " + getHint();
        }
        return message;
    }
}
