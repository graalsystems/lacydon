package graal.systems.core;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.io.Serializable;

/**
 * An error attached to a <strong>precise field</strong> of the request.
 *
 * <p>S3 — decision 1 of the contract. The {@code Error} schema only had {@code code},
 * {@code message}, {@code reason} and {@code hint}: no response could say WHICH field
 * of a form was at fault. The console had therefore had to invent its own convention, one
 * {@code mapServerError} per screen, which guesses the field from the text of the message.</p>
 *
 * <p>{@link #field} is a JSON Pointer (RFC 6901) relative to the request body for a body
 * field ({@code /name}, {@code /options/instanceType}), or the bare name of the parameter for a
 * query or path parameter ({@code resource_id}).</p>
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class FieldError implements Serializable {

    private String field;

    private String code;

    private String message;

    public String toString() {
        return getField() + ": [" + getCode() + "] " + getMessage();
    }
}
